"""Fail-closed tool gateway tests (OpenBot P0, slice 2).

The gateway is the single decision point before a tool handler runs. Its
decision order is fixed and fail-closed:

1. no policy configured -> deny
2. explicit Forbid beats explicit Permit
3. unknown tool (not declared in the policy) is treated as a write -> deny
4. any evaluation failure -> deny

A dispatcher without an attached gateway keeps its current behaviour
(compatibility); a dispatcher with an attached gateway denies before the
handler runs whenever the gateway denies.
"""
from __future__ import annotations

import pytest

from app.multiagent.agent_config import AgentConfig
from app.multiagent.tool_gateway import (
    GatewayDecision,
    ToolGateway,
    ToolPolicy,
    effect_from_risk_level,
)
from app.runtime.toolbox import ToolDispatcher, ToolRegistry


# ---------------------------------------------------------------------------
# Gateway unit tests: fixed decision order
# ---------------------------------------------------------------------------

def test_no_policy_denies_everything():
    gateway = ToolGateway(policy=None)

    decision = gateway.evaluate("text_reasoning")

    assert decision.allowed is False
    assert decision.reason == "no_policy"


def test_empty_policy_denies_everything_as_unknown():
    gateway = ToolGateway(policy=ToolPolicy())

    assert gateway.evaluate("text_reasoning").allowed is False
    assert gateway.evaluate("text_reasoning").reason == "unknown_tool_as_write"
    assert gateway.evaluate("anything.else").reason == "unknown_tool_as_write"


def test_permitted_tool_is_allowed():
    gateway = ToolGateway(policy=ToolPolicy(permit={"text_reasoning"}))

    decision = gateway.evaluate("text_reasoning")

    assert decision.allowed is True
    assert decision.reason == "permitted"


def test_forbid_beats_permit():
    gateway = ToolGateway(
        policy=ToolPolicy(permit={"text_reasoning"}, forbid={"text_reasoning"})
    )

    decision = gateway.evaluate("text_reasoning")

    assert decision.allowed is False
    assert decision.reason == "forbidden"


def test_unknown_tool_is_treated_as_write_and_denied():
    gateway = ToolGateway(policy=ToolPolicy(permit={"text_reasoning"}))

    decision = gateway.evaluate("shell.exec")

    assert decision.allowed is False
    assert decision.reason == "unknown_tool_as_write"


def test_unknown_tool_is_denied_even_when_caller_claims_it_is_a_read():
    gateway = ToolGateway(policy=ToolPolicy(permit={"text_reasoning"}))

    decision = gateway.evaluate("shell.exec", effect="read")

    assert decision.allowed is False
    assert decision.reason == "unknown_tool_as_write"


def test_known_write_tool_not_permitted_is_denied():
    gateway = ToolGateway(
        policy=ToolPolicy(permit={"text_reasoning"}, write_tools={"shell.exec"})
    )

    decision = gateway.evaluate("shell.exec", effect="write")

    assert decision.allowed is False
    assert decision.reason == "not_permitted"


def test_known_read_tool_not_permitted_is_denied():
    gateway = ToolGateway(
        policy=ToolPolicy(permit={"text_reasoning"}, read_tools={"repository.read"})
    )

    decision = gateway.evaluate("repository.read", effect="read")

    assert decision.allowed is False
    assert decision.reason == "not_permitted"


def test_invalid_tool_id_is_denied():
    gateway = ToolGateway(policy=ToolPolicy(permit={"text_reasoning"}))

    assert gateway.evaluate("").reason == "invalid_tool"
    assert gateway.evaluate("   ").reason == "invalid_tool"
    assert gateway.evaluate(None).reason == "invalid_tool"  # type: ignore[arg-type]


def test_evaluation_failure_denies():
    class ExplodingPolicy:
        @property
        def permit(self):  # noqa: D102 - test double
            raise RuntimeError("policy store unavailable")

        forbid = frozenset()
        write_tools = frozenset()
        read_tools = frozenset()

    gateway = ToolGateway(policy=ExplodingPolicy())  # type: ignore[arg-type]

    decision = gateway.evaluate("text_reasoning")

    assert decision.allowed is False
    assert decision.reason == "evaluation_error"


def test_policy_rejects_non_string_tool_names():
    with pytest.raises(ValueError, match="must contain only non-empty strings"):
        ToolPolicy(permit={"text_reasoning", 42})  # type: ignore[arg-type]


def test_policy_normalizes_and_dedupes_tool_names():
    policy = ToolPolicy(permit=[" text_reasoning ", "text_reasoning"])

    assert policy.permit == frozenset({"text_reasoning"})


def test_effect_from_risk_level():
    assert effect_from_risk_level("read_only") == "read"
    assert effect_from_risk_level("active_bounded") == "write"
    assert effect_from_risk_level("intervention") == "write"
    assert effect_from_risk_level("") == "write"


# ---------------------------------------------------------------------------
# Policy from the declarative agent config (slice 1)
# ---------------------------------------------------------------------------

def test_policy_from_granted_tools():
    policy = ToolPolicy.from_granted_tools(["text_reasoning", "agent_message.publish"])
    gateway = ToolGateway(policy=policy)

    assert gateway.evaluate("text_reasoning").allowed is True
    assert gateway.evaluate("agent_message.publish").allowed is True
    assert gateway.evaluate("shell.exec").allowed is False
    assert gateway.evaluate("shell.exec").reason == "unknown_tool_as_write"


def test_gateway_from_agent_config():
    config = AgentConfig(agent_id="mini-1", granted_tools=["text_reasoning"])
    gateway = ToolGateway.from_agent_config(config)

    assert gateway.evaluate("text_reasoning").allowed is True
    assert gateway.evaluate("shell.exec").allowed is False


def test_gateway_from_agent_config_defaults_to_text_reasoning():
    config = AgentConfig(agent_id="mini-1")
    gateway = ToolGateway.from_agent_config(config)

    assert gateway.evaluate("text_reasoning").allowed is True
    assert gateway.evaluate("repository.read").allowed is False


# ---------------------------------------------------------------------------
# Dispatcher integration: gateway gates before the handler runs
# ---------------------------------------------------------------------------

class _RecordingAdapter:
    def __init__(self) -> None:
        self.calls: list[dict[str, object]] = []

    def read(self, key):
        self.calls.append({"operation": "read", "key": key})
        return {"key": key}

    def write(self, value):
        self.calls.append({"operation": "write", "value": value})
        return {"written": value}


def _make_registry():
    return ToolRegistry(
        [
            {
                "tool_id": "sample.read",
                "version": "1.0.0",
                "description": "Read sample data",
                "capability": "sample.read",
                "adapter_id": "sample_adapter",
                "operation": "read",
                "authorization_capability": "sample_adapter",
                "input_schema": {
                    "type": "object",
                    "properties": {"key": {"type": "string"}},
                    "required": ["key"],
                    "additionalProperties": False,
                },
                "output_schema": {
                    "type": "object",
                    "properties": {"key": {"type": "string"}},
                    "required": ["key"],
                    "additionalProperties": False,
                },
            },
            {
                "tool_id": "sample.write",
                "version": "1.0.0",
                "description": "Write sample data",
                "capability": "sample.write",
                "adapter_id": "sample_adapter",
                "operation": "write",
                "authorization_capability": "sample_adapter",
                "risk_level": "active",
                "idempotency_mode": "process",
                "requires_idempotency_key": True,
                "input_schema": {
                    "type": "object",
                    "properties": {"value": {"type": "string"}},
                    "required": ["value"],
                    "additionalProperties": False,
                },
            },
        ]
    )


def _make_dispatcher(registry, adapter, gateway=None):
    from app.application.security.capability_authorizer import (
        CapabilityAuthorizer as LegacyCapabilityAuthorizer,
    )
    from app.runtime.toolbox import ToolAuthorizationDecision
    from datetime import datetime, timedelta, timezone

    class _Authorizer(LegacyCapabilityAuthorizer):
        def authorize_tool(self, request, manifest):
            approval_id = request.approval_id
            self.authorize(
                user="test-principal",
                capability_name=manifest.authorization_capability,
                payload={
                    "scope": request.scope,
                    "human_confirmed": bool(approval_id),
                },
            )
            return ToolAuthorizationDecision(
                granted=True,
                principal_id="test-principal",
                session_id="test-session",
                tool_id=manifest.tool_id,
                tool_version=manifest.version,
                capability=request.capability or manifest.capabilities[0],
                scope=request.scope,
                operation=manifest.operation,
                approval_id=approval_id,
                correlation_id=request.correlation_id,
                expires_at=datetime.now(timezone.utc) + timedelta(minutes=1),
            )

    authorizer = _Authorizer(
        allowlist={"sample_adapter"}, require_confirmation_for=set()
    )
    return ToolDispatcher(
        registry,
        resolver=lambda adapter_id: (
            adapter if adapter_id == "sample_adapter" else None
        ),
        authorizer=authorizer,
        gateway=gateway,
    )


def test_dispatcher_without_gateway_keeps_current_behaviour():
    adapter = _RecordingAdapter()
    dispatcher = _make_dispatcher(_make_registry(), adapter, gateway=None)

    result = dispatcher.dispatch(
        {"tool_id": "sample.read", "arguments": {"key": "k1"}, "scope": "local"}
    )

    assert result.success is True
    assert adapter.calls == [{"operation": "read", "key": "k1"}]


def test_dispatcher_gateway_permit_allows_handler_to_run():
    adapter = _RecordingAdapter()
    gateway = ToolGateway(policy=ToolPolicy(permit={"sample.read"}))
    dispatcher = _make_dispatcher(_make_registry(), adapter, gateway=gateway)

    result = dispatcher.dispatch(
        {"tool_id": "sample.read", "arguments": {"key": "k1"}, "scope": "local"}
    )

    assert result.success is True
    assert adapter.calls == [{"operation": "read", "key": "k1"}]


def test_dispatcher_gateway_deny_blocks_before_handler():
    adapter = _RecordingAdapter()
    gateway = ToolGateway(policy=ToolPolicy(permit={"text_reasoning"}))
    dispatcher = _make_dispatcher(_make_registry(), adapter, gateway=gateway)

    result = dispatcher.dispatch(
        {"tool_id": "sample.read", "arguments": {"key": "k1"}, "scope": "local"}
    )

    assert result.success is False
    assert result.status == "rejected"
    assert result.error_code == "gateway_denied"
    assert adapter.calls == []


def test_dispatcher_gateway_forbid_blocks_before_handler():
    adapter = _RecordingAdapter()
    gateway = ToolGateway(
        policy=ToolPolicy(permit={"sample.read"}, forbid={"sample.read"})
    )
    dispatcher = _make_dispatcher(_make_registry(), adapter, gateway=gateway)

    result = dispatcher.dispatch(
        {"tool_id": "sample.read", "arguments": {"key": "k1"}, "scope": "local"}
    )

    assert result.success is False
    assert result.error_code == "gateway_denied"
    assert adapter.calls == []


def test_dispatcher_gateway_unknown_write_tool_is_denied_as_write():
    adapter = _RecordingAdapter()
    gateway = ToolGateway(policy=ToolPolicy(permit={"sample.read"}))
    dispatcher = _make_dispatcher(_make_registry(), adapter, gateway=gateway)

    result = dispatcher.dispatch(
        {
            "tool_id": "sample.write",
            "arguments": {"value": "v1"},
            "scope": "local",
            "approval_id": "appr-1",
            "idempotency_key": "idem-1",
        }
    )

    assert result.success is False
    assert result.error_code == "gateway_denied"
    assert adapter.calls == []


def test_dispatcher_gateway_with_no_policy_denies_everything():
    adapter = _RecordingAdapter()
    gateway = ToolGateway(policy=None)
    dispatcher = _make_dispatcher(_make_registry(), adapter, gateway=gateway)

    result = dispatcher.dispatch(
        {"tool_id": "sample.read", "arguments": {"key": "k1"}, "scope": "local"}
    )

    assert result.success is False
    assert result.error_code == "gateway_denied"
    assert adapter.calls == []


def test_dispatcher_gateway_evaluation_failure_denies():
    adapter = _RecordingAdapter()

    class _ExplodingGateway:
        def evaluate(self, tool_id, *, effect=None):
            raise RuntimeError("gateway unavailable")

    dispatcher = _make_dispatcher(_make_registry(), adapter, gateway=_ExplodingGateway())

    result = dispatcher.dispatch(
        {"tool_id": "sample.read", "arguments": {"key": "k1"}, "scope": "local"}
    )

    assert result.success is False
    assert result.error_code == "gateway_denied"
    assert adapter.calls == []


def test_gateway_decision_is_a_plain_record():
    decision = GatewayDecision(allowed=True, reason="permitted", detail="ok")

    assert decision.to_dict() == {
        "allowed": True,
        "reason": "permitted",
        "detail": "ok",
    }
