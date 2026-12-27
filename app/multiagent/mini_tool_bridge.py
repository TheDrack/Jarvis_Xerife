"""Tool bridge for the mini-agent worker (MINI_TOOL_EXECUTOR_VERIFIED).

The mini worker cycle is text-only: it heartbeats, claims and calls the
text handler. Advertising a tool capability without an executor made a
mini eligible for tasks it could not execute (ChatGPT audit, 2026-12-27).
This bridge connects the cycle to the ToolDispatcher for capabilities
with a proven executor, behind a flag that is off by default:

- Flag off: executor capabilities are not advertised (locally or at the
  server heartbeat), so the mini never claims a tool task.
- Flag on + grant: a task requiring the capability carries a structured
  ``tool_call`` in its JSON context (the queue has no ``context``
  column, so the worker derives that context from a ``tool_call``
  constraint on claim); the bridge dispatches it through
  the ToolDispatcher with the worker principal and the host grant.
- Flag on without grant: refused before any repository read.
- Text tasks keep going to the text handler untouched.

Provisioning the grant on a real mini stays an operator gate; nothing
here grants anything by itself.
"""
from __future__ import annotations

import json
import os
from collections.abc import Callable, Mapping
from datetime import datetime, timezone
from typing import Any

from app.adapters.infrastructure.agent_worker_credentials import (
    WORLD_MODEL_READ_CAPABILITY,
)

from .tool_gateway import ToolGateway, ToolPolicy
from .transport import AgentMessage

BRIDGE_FLAG_ENV = "JARVIS_MINI_TOOL_BRIDGE_ENABLED"

# Capabilities with a proven executor in the mini cycle, mapped to the
# tool ids the bridge may dispatch for them. A capability absent here
# must never be advertised by a mini, grant or not.
EXECUTOR_TOOLS: dict[str, tuple[str, ...]] = {
    WORLD_MODEL_READ_CAPABILITY: (
        "intelligence.world_model.query_entity",
        "intelligence.world_model.get_snapshot",
    ),
}

_TOOL_VERSION = "1.0.0"
_FORBIDDEN_ARGUMENT_KEYS = frozenset(
    {"principal", "principal_id", "scope", "grant", "sources", "authorization_id"}
)


def bridge_enabled(env: Mapping[str, str] | None = None) -> bool:
    """The bridge flag, off by default."""
    source = os.environ if env is None else env
    return source.get(BRIDGE_FLAG_ENV, "").strip().lower() in {
        "1",
        "true",
        "yes",
        "on",
    }


def advertised_tools(
    granted_tools: Any, *, enabled: bool
) -> tuple[str, ...]:
    """Tools a mini may advertise: executor capabilities only with bridge."""
    tools = tuple(str(tool).strip() for tool in granted_tools if str(tool).strip())
    if enabled:
        return tools
    return tuple(tool for tool in tools if tool not in EXECUTOR_TOOLS)


def narrow_credential_tools(
    credential_tools: Any, locally_advertised: Any
) -> list[str]:
    """Server-side heartbeat narrowing.

    The credential record stays the authority and local advertisement can
    never widen it. Executor capabilities survive only when the worker
    locally advertises them (bridge on, executor present); every other
    credential tool is kept so older clients keep working.
    """
    advertised = {str(tool).strip() for tool in (locally_advertised or ())}
    kept: list[str] = []
    for tool in credential_tools or ():
        name = str(tool).strip()
        if not name:
            continue
        if name in EXECUTOR_TOOLS and name not in advertised:
            continue
        kept.append(name)
    return kept


def build_world_model_dispatcher(
    *, agent_id: str, granted_tools: Any, adapter: Any = None
) -> Any:
    """ToolDispatcher for the bridge: worker principal + host grant.

    The principal carries only the granted capabilities; the adapter
    issues its TrustedScopeContext from the server-side host grant env.
    Without either, dispatch fails closed before any read.
    """
    from app.adapters.infrastructure.intelligence.world_model_query_adapter import (
        WorldModelQueryAdapter,
    )
    from app.runtime.toolbox import ToolDispatcher, ToolRegistry
    from app.runtime.toolbox.host_authorization import (
        HostToolAuthorizationPolicy,
        TrustedToolPrincipal,
    )

    tool_adapter = adapter if adapter is not None else WorldModelQueryAdapter()
    # No agent_id: task/attempt binding resolvers are host-persisted
    # state the mini process does not own; the claimed task already
    # came from the authenticated queue. Capability grant is enforced
    # against this principal, host grant against the adapter context.
    principal = TrustedToolPrincipal(
        principal_id=f"worker:{agent_id}",
        session_id=f"mini-bridge:{agent_id}",
        capabilities=frozenset(
            str(tool).strip() for tool in granted_tools if str(tool).strip()
        ),
    )
    permitted = tuple(
        tool_id for tool_ids in EXECUTOR_TOOLS.values() for tool_id in tool_ids
    )
    return ToolDispatcher(
        ToolRegistry.from_file(),
        resolver=lambda adapter_id: (
            tool_adapter if adapter_id == "world_model_query_adapter" else None
        ),
        authorizer=HostToolAuthorizationPolicy(
            principal_resolver=lambda: principal,
            clock=lambda: datetime.now(timezone.utc),
        ),
        gateway=ToolGateway(policy=ToolPolicy.from_granted_tools(permitted)),
    )


class MiniToolBridgeHandler:
    """Wrap the text handler; route tool tasks to the ToolDispatcher."""

    def __init__(
        self,
        *,
        text_handler: Callable[[AgentMessage], Mapping[str, Any]],
        agent_id: str,
        granted_tools: Any,
        enabled: bool,
        dispatcher: Any = None,
        adapter: Any = None,
    ) -> None:
        self._text_handler = text_handler
        self.agent_id = agent_id
        self.granted_tools = tuple(
            str(tool).strip() for tool in granted_tools if str(tool).strip()
        )
        self.enabled = bool(enabled)
        self._dispatcher = dispatcher
        self._adapter = adapter

    def close(self) -> None:
        close = getattr(self._text_handler, "close", None)
        if callable(close):
            close()

    def _get_dispatcher(self) -> Any:
        if self._dispatcher is None:
            self._dispatcher = build_world_model_dispatcher(
                agent_id=self.agent_id,
                granted_tools=self.granted_tools,
                adapter=self._adapter,
            )
        return self._dispatcher

    def __call__(self, message: AgentMessage) -> Mapping[str, Any]:
        payload = message.payload or {}
        required = {
            str(tool).strip()
            for tool in (payload.get("required_tools") or ())
            if str(tool).strip()
        }
        executor_required = required & set(EXECUTOR_TOOLS)
        if not executor_required:
            return self._text_handler(message)
        if not self.enabled:
            return self._failure(
                "mini_tool_bridge_disabled",
                "Tool bridge is disabled; executor capability not advertised.",
            )
        missing_grant = executor_required - set(self.granted_tools)
        if missing_grant:
            return self._failure(
                "mini_tool_grant_missing",
                "Worker grant does not include: " + ", ".join(sorted(missing_grant)),
            )
        tool_call = self._parse_tool_call(payload.get("context"))
        if tool_call is None:
            return self._failure(
                "mini_tool_call_missing",
                "Tool task context must carry a JSON tool_call with tool_id and arguments.",
            )
        tool_id, arguments = tool_call
        allowed = {
            allowed_id
            for capability in executor_required
            for allowed_id in EXECUTOR_TOOLS[capability]
        }
        if tool_id not in allowed:
            return self._failure(
                "mini_tool_not_allowed",
                f"Tool {tool_id!r} is not an executor tool for the required capability.",
            )
        if _FORBIDDEN_ARGUMENT_KEYS & set(arguments):
            return self._failure(
                "mini_tool_arguments_forbidden",
                "Tool arguments must not carry principal, scope or grant.",
            )
        result = self._get_dispatcher().dispatch(
            {
                "tool_id": tool_id,
                "tool_version": _TOOL_VERSION,
                "arguments": arguments,
                "scope": "world_model:read",
            }
        )
        if not result.success:
            return self._failure(
                result.error_code or "mini_tool_dispatch_failed",
                result.error_message or "Tool dispatch failed.",
            )
        return {
            "success": True,
            "tool_id": tool_id,
            "output": result.output,
        }

    @staticmethod
    def _failure(code: str, message: str) -> dict[str, Any]:
        return {"success": False, "error_code": code, "error": message}

    @staticmethod
    def _parse_tool_call(context: Any) -> tuple[str, dict[str, Any]] | None:
        if isinstance(context, Mapping):
            data: Any = context
        elif isinstance(context, str) and context.strip():
            try:
                data = json.loads(context)
            except ValueError:
                return None
        else:
            return None
        if not isinstance(data, Mapping):
            return None
        tool_call = data.get("tool_call")
        if not isinstance(tool_call, Mapping):
            return None
        tool_id = tool_call.get("tool_id")
        arguments = tool_call.get("arguments") or {}
        if not isinstance(tool_id, str) or not tool_id.strip():
            return None
        if not isinstance(arguments, Mapping):
            return None
        return tool_id.strip(), dict(arguments)


__all__ = [
    "BRIDGE_FLAG_ENV",
    "EXECUTOR_TOOLS",
    "MiniToolBridgeHandler",
    "advertised_tools",
    "bridge_enabled",
    "build_world_model_dispatcher",
    "narrow_credential_tools",
]
