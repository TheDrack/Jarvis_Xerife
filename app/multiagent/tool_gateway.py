"""Single fail-closed tool gateway (OpenBot P0, slice 2).

The gateway is the one decision point that runs before a tool handler
executes. It never grants anything by itself: it only permits what an
explicit operator policy allows, and denies everything else. Its decision
order is fixed:

1. No policy configured -> deny (``no_policy``).
2. Explicit Forbid beats explicit Permit (``forbidden``).
3. Unknown tool (not declared anywhere in the policy) is treated as a
   write and denied (``unknown_tool_as_write``). A caller claiming an
   unknown tool is a read cannot downgrade it.
4. A known tool that is not permitted -> deny (``not_permitted``).
5. Any evaluation failure -> deny (``evaluation_error``).
6. An invalid tool id -> deny (``invalid_tool``).

Two different "no policy" states exist, deliberately:

- A ``ToolDispatcher`` with **no gateway attached** keeps its current
  behaviour (compatibility: the gateway is opt-in at wiring time).
- A ``ToolGateway`` with **policy ``None``** denies every call
  (fail-closed: the gateway is in the path but has no policy to apply).

A policy is built from the declarative agent config (slice 1):
``ToolPolicy.from_granted_tools(config.granted_tools)`` turns the
agent's granted tools into the permit list. The server-side credential
record remains the authority for eligibility and authorization; this
gateway is a local, fail-closed policy gate, not a grant.

The module itself is stdlib-only (no third-party imports of its own), so
the gateway logic can be reused from minimal runtimes. Note that importing
it as ``app.multiagent.tool_gateway`` still runs the ``app.multiagent``
package ``__init__``; the dispatcher therefore imports it lazily and
denies the call if the import itself fails.
"""
from __future__ import annotations

from dataclasses import dataclass
from types import SimpleNamespace
from typing import Any

EFFECT_READ = "read"
EFFECT_WRITE = "write"

REASON_NO_POLICY = "no_policy"
REASON_FORBIDDEN = "forbidden"
REASON_PERMITTED = "permitted"
REASON_UNKNOWN_TOOL_AS_WRITE = "unknown_tool_as_write"
REASON_NOT_PERMITTED = "not_permitted"
REASON_EVALUATION_ERROR = "evaluation_error"
REASON_INVALID_TOOL = "invalid_tool"


def effect_from_risk_level(risk_level: str) -> str:
    """Map a manifest risk level to the gateway effect class.

    Only ``read_only`` is a read; every other risk level (``active``,
    ``active_bounded``, ``intervention``, unknown) is a write.
    """
    return EFFECT_READ if risk_level == "read_only" else EFFECT_WRITE


def _normalize_tool_names(values: Any, label: str) -> frozenset[str]:
    """Normalize a tool-name collection: strip, drop empties, dedupe."""
    if values is None:
        return frozenset()
    if isinstance(values, (str, bytes)):
        raise ValueError(f"{label} must be a collection of non-empty strings, not a string")
    try:
        items = tuple(values)
    except TypeError as exc:
        raise ValueError(f"{label} must be a collection of non-empty strings") from exc
    normalized: set[str] = set()
    for item in items:
        if not isinstance(item, str) or not item.strip():
            raise ValueError(f"{label} must contain only non-empty strings")
        normalized.add(item.strip())
    return frozenset(normalized)


@dataclass(frozen=True)
class GatewayDecision:
    """One gateway verdict: whether the call may proceed, and why."""

    allowed: bool
    reason: str
    detail: str = ""

    def to_dict(self) -> dict[str, Any]:
        return {"allowed": self.allowed, "reason": self.reason, "detail": self.detail}


@dataclass(frozen=True)
class ToolPolicy:
    """Operator policy for one agent: what it may call, and what it may not.

    ``permit`` lists the tools explicitly allowed. ``forbid`` lists tools
    explicitly denied and wins over ``permit`` at evaluation time.
    ``write_tools`` / ``read_tools`` declare the known effect class of a
    tool; a tool declared in neither set is unknown to the policy and is
    treated as a write (denied) when it is not explicitly permitted.
    """

    permit: frozenset[str] = frozenset()
    forbid: frozenset[str] = frozenset()
    write_tools: frozenset[str] = frozenset()
    read_tools: frozenset[str] = frozenset()

    def __post_init__(self) -> None:
        object.__setattr__(self, "permit", _normalize_tool_names(self.permit, "permit"))
        object.__setattr__(self, "forbid", _normalize_tool_names(self.forbid, "forbid"))
        object.__setattr__(
            self, "write_tools", _normalize_tool_names(self.write_tools, "write_tools")
        )
        object.__setattr__(
            self, "read_tools", _normalize_tool_names(self.read_tools, "read_tools")
        )

    @classmethod
    def from_granted_tools(cls, granted_tools: Any) -> ToolPolicy:
        """Build a permit-only policy from an agent's granted tools."""
        return cls(permit=_normalize_tool_names(granted_tools, "granted_tools"))

    def declares(self, tool_id: str) -> bool:
        """Whether the policy says anything at all about this tool."""
        return (
            tool_id in self.permit
            or tool_id in self.forbid
            or tool_id in self.write_tools
            or tool_id in self.read_tools
        )


class ToolGateway:
    """Fail-closed gate evaluated before a tool handler runs."""

    def __init__(self, policy: ToolPolicy | Any | None) -> None:
        self._policy = policy

    @property
    def is_configured(self) -> bool:
        """Whether a policy is attached (None means deny everything)."""
        return self._policy is not None

    @classmethod
    def from_agent_config(cls, config: Any) -> ToolGateway:
        """Build a gateway whose permit list is the config's granted tools.

        Accepts an AgentConfig (slice 1) or any object exposing
        ``granted_tools``. No policy is attached for tools outside the
        granted list: they are unknown and therefore denied as writes.
        """
        granted = getattr(config, "granted_tools", None)
        if granted is None:
            raise ValueError("agent config has no granted_tools")
        return cls(policy=ToolPolicy.from_granted_tools(granted))

    def evaluate(self, tool_id: Any, *, effect: str | None = None) -> GatewayDecision:
        """Decide one tool call, in the fixed fail-closed order.

        ``effect`` (``"read"`` | ``"write"`` | ``None``) is the caller's
        classification (from the tool manifest's risk level). It only
        refines the audit detail: an unknown tool is denied as a write
        even when the caller claims it is a read.
        """
        try:
            policy = self._policy
            if policy is None:
                return GatewayDecision(
                    allowed=False,
                    reason=REASON_NO_POLICY,
                    detail="no tool policy is configured for this gateway",
                )
            if not isinstance(tool_id, str) or not tool_id.strip():
                return GatewayDecision(
                    allowed=False,
                    reason=REASON_INVALID_TOOL,
                    detail="tool id must be a non-empty string",
                )
            tool = tool_id.strip()
            # Forbid is checked before Permit: an explicit denial always wins.
            if tool in policy.forbid:
                return GatewayDecision(
                    allowed=False,
                    reason=REASON_FORBIDDEN,
                    detail=f"tool {tool!r} is explicitly forbidden by policy",
                )
            if tool in policy.permit:
                return GatewayDecision(
                    allowed=True,
                    reason=REASON_PERMITTED,
                    detail=f"tool {tool!r} is explicitly permitted by policy",
                )
            # Nothing explicitly permitted is allowed. An undeclared tool
            # may mutate state, so it is treated as a write and denied.
            if not policy.declares(tool):
                claimed = f" (caller claimed effect {effect!r})" if effect else ""
                return GatewayDecision(
                    allowed=False,
                    reason=REASON_UNKNOWN_TOOL_AS_WRITE,
                    detail=(
                        f"tool {tool!r} is not declared in the policy; "
                        f"unknown tools are treated as writes and denied{claimed}"
                    ),
                )
            return GatewayDecision(
                allowed=False,
                reason=REASON_NOT_PERMITTED,
                detail=f"tool {tool!r} is known to the policy but not permitted",
            )
        except Exception as exc:  # noqa: BLE001 - fail closed on any evaluation fault
            return GatewayDecision(
                allowed=False,
                reason=REASON_EVALUATION_ERROR,
                detail=f"policy evaluation failed: {exc}",
            )


def evaluate_gateway_for_dispatch(
    gateway: Any, tool_id: str, *, risk_level: str
) -> SimpleNamespace:
    """Evaluate a gateway for one dispatch, normalizing any failure to deny.

    Used by the dispatcher so a malformed gateway, a gateway without an
    ``evaluate`` method, or a verdict without an ``allowed`` flag can never
    let a call through. Returns a namespace with ``allowed``, ``reason``
    and ``detail``.
    """
    try:
        evaluate = getattr(gateway, "evaluate", None)
        if not callable(evaluate):
            return SimpleNamespace(
                allowed=False,
                reason=REASON_EVALUATION_ERROR,
                detail="gateway has no evaluate method",
            )
        decision = evaluate(tool_id, effect=effect_from_risk_level(risk_level))
        return SimpleNamespace(
            allowed=bool(getattr(decision, "allowed", False)),
            reason=str(getattr(decision, "reason", REASON_EVALUATION_ERROR)),
            detail=str(getattr(decision, "detail", "")),
        )
    except Exception as exc:  # noqa: BLE001 - fail closed on any evaluation fault
        return SimpleNamespace(
            allowed=False,
            reason=REASON_EVALUATION_ERROR,
            detail=f"gateway evaluation failed: {exc}",
        )
