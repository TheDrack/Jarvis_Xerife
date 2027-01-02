# -*- coding: utf-8 -*-
"""Wiring dos hooks-garantia no ToolDispatcher (fila C, fatia 2).

Sem registro anexado o dispatcher mantém o comportamento atual; com
registro, block/confirm impede execução antes do adapter, caminho
permitido passa e registro quebrado falha fechado.
"""

from datetime import datetime, timedelta, timezone

import pytest

from app.application.security.capability_authorizer import (
    CapabilityAuthorizer as LegacyCapabilityAuthorizer,
)
from app.domain.orchestration.guarantee_hooks import default_guarantee_hooks
from app.runtime.toolbox import (
    ToolAuthorizationDecision,
    ToolDispatcher,
    ToolRegistry,
)

FAKE_GITHUB_TOKEN = "ghp_" + "A" * 36


class CapabilityAuthorizer(LegacyCapabilityAuthorizer):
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


class SampleAdapter:
    def __init__(self):
        self.calls = []

    def read(self, key):
        self.calls.append(("read", key))
        return {"key": key}

    def intervene(self, value):
        self.calls.append(("intervene", value))
        return {"done": value}


@pytest.fixture
def registry():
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
                "tool_id": "sample.intervene",
                "version": "1.0.0",
                "description": "Intervention sample",
                "capability": "sample.intervene",
                "adapter_id": "sample_adapter",
                "operation": "intervene",
                "authorization_capability": "sample_adapter",
                "risk_level": "intervention",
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


def make_dispatcher(registry, adapter, hooks="default"):
    return ToolDispatcher(
        registry,
        resolver=lambda adapter_id: (
            adapter if adapter_id == "sample_adapter" else None
        ),
        authorizer=CapabilityAuthorizer(
            allowlist={"sample_adapter"}, require_confirmation_for=set()
        ),
        guarantee_hooks=(
            default_guarantee_hooks() if hooks == "default" else hooks
        ),
    )


def test_without_hooks_dispatcher_behavior_unchanged(registry):
    adapter = SampleAdapter()
    dispatcher = make_dispatcher(registry, adapter, hooks=None)
    result = dispatcher.dispatch(
        {"tool_id": "sample.read", "arguments": {"key": FAKE_GITHUB_TOKEN}}
    )
    assert result.success
    assert adapter.calls == [("read", FAKE_GITHUB_TOKEN)]


def test_secret_argument_blocked_before_adapter(registry):
    adapter = SampleAdapter()
    hooks = default_guarantee_hooks()
    dispatcher = make_dispatcher(registry, adapter, hooks=hooks)
    result = dispatcher.dispatch(
        {"tool_id": "sample.read", "arguments": {"key": FAKE_GITHUB_TOKEN}}
    )
    assert not result.success
    assert result.status == "rejected"
    assert result.error_code == "hook_blocked"
    assert FAKE_GITHUB_TOKEN not in (result.error_message or "")
    assert adapter.calls == []
    assert hooks.audit_records()


def test_clean_call_passes_with_hooks_attached(registry):
    adapter = SampleAdapter()
    dispatcher = make_dispatcher(registry, adapter)
    result = dispatcher.dispatch(
        {"tool_id": "sample.read", "arguments": {"key": "status"}}
    )
    assert result.success
    assert result.output == {"key": "status"}
    assert adapter.calls == [("read", "status")]


def test_intervention_without_approval_asks_confirmation_first(registry):
    adapter = SampleAdapter()
    dispatcher = make_dispatcher(registry, adapter)
    result = dispatcher.dispatch(
        {
            "tool_id": "sample.intervene",
            "arguments": {"value": "x"},
            "idempotency_key": "k1",
        }
    )
    assert not result.success
    assert result.error_code == "hook_confirmation_required"
    assert adapter.calls == []


def test_intervention_with_approval_passes_hooks_and_gates(registry):
    adapter = SampleAdapter()
    dispatcher = make_dispatcher(registry, adapter)
    result = dispatcher.dispatch(
        {
            "tool_id": "sample.intervene",
            "arguments": {"value": "x"},
            "idempotency_key": "k2",
            "approval_id": "approval-1",
        }
    )
    assert result.success
    assert adapter.calls == [("intervene", "x")]


def test_post_hook_block_withholds_success_and_idempotent_duplicate(registry):
    from app.domain.orchestration.guarantee_hooks import (
        GuaranteeHook,
        HookDecision,
        HookPhase,
        HookRegistry,
        HookVerdict,
    )

    hooks = HookRegistry(
        [
            GuaranteeHook(
                name="post_block",
                phase=HookPhase.POST,
                convention="teste",
                check=lambda c, o: HookVerdict(
                    "post_block",
                    HookPhase.POST,
                    HookDecision.BLOCK,
                    "post_condition_missing",
                ),
            )
        ]
    )
    adapter = SampleAdapter()
    dispatcher = make_dispatcher(registry, adapter, hooks=hooks)
    request = {
        "tool_id": "sample.intervene",
        "arguments": {"value": "x"},
        "idempotency_key": "k-post",
        "approval_id": "approval-1",
    }
    first = dispatcher.dispatch(request)
    assert not first.success
    assert first.error_code == "hook_post_blocked"
    assert first.output is None
    # Repetição com a mesma chave não ressuscita o sucesso bloqueado:
    # executa de novo e bloqueia de novo, nunca devolve duplicate ok.
    second = dispatcher.dispatch(request)
    assert not second.success
    assert second.status != "duplicate"


def test_broken_hook_registry_fails_closed(registry):
    class BrokenRegistry:
        def evaluate_pre(self, _context):
            raise RuntimeError("registry down")

        def evaluate_post(self, _context, _outcome):
            raise RuntimeError("registry down")

    adapter = SampleAdapter()
    dispatcher = make_dispatcher(registry, adapter, hooks=BrokenRegistry())
    result = dispatcher.dispatch(
        {"tool_id": "sample.read", "arguments": {"key": "status"}}
    )
    assert not result.success
    assert result.error_code == "hook_evaluation_failed"
    assert adapter.calls == []
