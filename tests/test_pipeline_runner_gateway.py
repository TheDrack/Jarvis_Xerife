# -*- coding: utf-8 -*-
"""Tests for B1: the pipeline_runner builds its tool dispatcher WITH the
fail-closed gateway, using the declarative agent config as the single
policy source (user decision A1+B1, 2026-12-11).

- No config for the runner's agent -> the gateway denies every tool call.
- Config present -> only the granted tools are permitted.
- Config resolution failure (explicit file missing, wrong agent, ...) ->
  fail closed: every tool call is denied, no exception escapes.
- The dispatcher the runner builds always carries a gateway; nothing
  runs ungated through the pipeline_runner anymore.
"""

from datetime import datetime, timedelta, timezone
from unittest.mock import patch

import pytest

from app.multiagent.agent_config import AgentConfig
from app.runtime.pipeline_runner import (
    _build_tool_gateway,
    _get_tool_dispatcher,
)
from app.runtime.toolbox import ToolDispatcher, ToolRegistry


def _agent_config(granted_tools):
    return AgentConfig(
        agent_id="mini-freellmapi-1",
        granted_tools=list(granted_tools),
    )


class TestBuildToolGateway:
    """_build_tool_gateway resolves the policy from the declarative config."""

    def test_no_config_denies_everything(self):
        """Without a config for the runner's agent, every call is denied."""
        with patch(
            "app.multiagent.agent_config.resolve_agent_config",
            return_value=None,
        ):
            gateway = _build_tool_gateway("mini-freellmapi-1")

        assert gateway is not None
        decision = gateway.evaluate("sample.read", effect="read")
        assert decision.allowed is False
        assert decision.reason == "no_policy"
        decision = gateway.evaluate("sample.write", effect="write")
        assert decision.allowed is False
        assert decision.reason == "no_policy"

    def test_config_permits_only_granted_tools(self):
        """With a config, the gateway permits the granted tools and denies the rest."""
        with patch(
            "app.multiagent.agent_config.resolve_agent_config",
            return_value=_agent_config(["sample.read"]),
        ):
            gateway = _build_tool_gateway("mini-freellmapi-1")

        assert gateway.evaluate("sample.read", effect="read").allowed is True
        assert gateway.evaluate("sample.write", effect="write").allowed is False
        assert gateway.evaluate("other.tool", effect="read").allowed is False

    def test_resolution_failure_denies_everything(self):
        """A misconfigured explicit config (missing file, wrong agent) fails closed."""
        with patch(
            "app.multiagent.agent_config.resolve_agent_config",
            side_effect=FileNotFoundError("agent config file does not exist"),
        ):
            gateway = _build_tool_gateway("mini-freellmapi-1")

        assert gateway is not None
        decision = gateway.evaluate("sample.read", effect="read")
        assert decision.allowed is False
        assert decision.reason == "no_policy"

    def test_gateway_uses_runner_agent_id_from_env(self):
        """The agent id comes from JARVIS_AGENT_ID (same convention as the worker)."""
        with (
            patch.dict("os.environ", {"JARVIS_AGENT_ID": "pipeline-agent-1"}),
            patch(
                "app.multiagent.agent_config.resolve_agent_config",
                return_value=_agent_config(["sample.read"]),
            ) as resolve,
        ):
            gateway = _build_tool_gateway()

        resolve.assert_called_once_with("pipeline-agent-1")
        assert gateway.evaluate("sample.read", effect="read").allowed is True

    def test_deny_all_gateway_denies_everything(self):
        """The fallback gateway (real gateway module unavailable) denies all."""
        from app.runtime.pipeline_runner import _DenyAllGateway

        gateway = _DenyAllGateway()
        assert gateway.evaluate("sample.read", effect="read").allowed is False
        assert gateway.evaluate("sample.write", effect="write").allowed is False


class TestGetToolDispatcher:
    """The dispatcher the runner builds always carries a gateway."""

    def test_dispatcher_has_gateway_attached(self):
        """_get_tool_dispatcher passes a gateway to ToolDispatcher."""
        with patch(
            "app.multiagent.agent_config.resolve_agent_config",
            return_value=_agent_config(["sample.read"]),
        ):
            dispatcher = _get_tool_dispatcher()

        assert dispatcher._gateway is not None
        assert dispatcher._gateway.evaluate("sample.read", effect="read").allowed is True
        assert dispatcher._gateway.evaluate("sample.write", effect="write").allowed is False

    def test_dispatcher_without_config_denies_everything(self):
        """Without a config, the attached gateway has no policy (deny all)."""
        with patch(
            "app.multiagent.agent_config.resolve_agent_config",
            return_value=None,
        ):
            dispatcher = _get_tool_dispatcher()

        assert dispatcher._gateway is not None
        assert dispatcher._gateway.evaluate("sample.read", effect="read").allowed is False


# ---------------------------------------------------------------------------
# Dispatcher integration: the B1 gateway gates a real dispatch
# ---------------------------------------------------------------------------

class _RecordingAdapter:
    def __init__(self) -> None:
        self.calls: list[dict[str, object]] = []

    def read(self, key):
        self.calls.append({"operation": "read", "key": key})
        return {"key": key}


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


def _make_dispatcher(registry, adapter, gateway):
    from app.application.security.capability_authorizer import (
        CapabilityAuthorizer as LegacyCapabilityAuthorizer,
    )
    from app.runtime.toolbox import ToolAuthorizationDecision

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


class TestB1GatewayGatesDispatch:
    """The gateway built from the agent config gates a real dispatcher."""

    def test_granted_tool_runs_and_ungranted_tool_is_denied(self):
        adapter = _RecordingAdapter()
        with patch(
            "app.multiagent.agent_config.resolve_agent_config",
            return_value=_agent_config(["sample.read"]),
        ):
            gateway = _build_tool_gateway("mini-freellmapi-1")
        dispatcher = _make_dispatcher(_make_registry(), adapter, gateway)

        allowed = dispatcher.dispatch(
            {"tool_id": "sample.read", "arguments": {"key": "k1"}, "scope": "local"}
        )
        assert allowed.success is True
        assert len(adapter.calls) == 1

        # A tool not in the granted list is denied before the handler runs.
        denied = dispatcher.dispatch(
            {"tool_id": "sample.write", "arguments": {"value": "v"}, "scope": "local"}
        )
        assert denied.success is False
        assert denied.error_code == "gateway_denied"
        assert len(adapter.calls) == 1

    def test_no_config_denies_even_a_registered_tool(self):
        adapter = _RecordingAdapter()
        with patch(
            "app.multiagent.agent_config.resolve_agent_config",
            return_value=None,
        ):
            gateway = _build_tool_gateway("mini-freellmapi-1")
        dispatcher = _make_dispatcher(_make_registry(), adapter, gateway)

        result = dispatcher.dispatch(
            {"tool_id": "sample.read", "arguments": {"key": "k1"}, "scope": "local"}
        )
        assert result.success is False
        assert result.error_code == "gateway_denied"
        assert adapter.calls == []
