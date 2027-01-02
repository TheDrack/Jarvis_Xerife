# -*- coding: utf-8 -*-
"""Hooks-garantia ligados na raiz de composição do pipeline_runner.

Unidade pendente do bloqueio registrado no ledger (28-29/12/2026):
``default_guarantee_hooks()`` só tinha call sites em testes e o
``ToolDispatcher`` construído por ``_get_tool_dispatcher()`` rodava sem
``guarantee_hooks``. Estes testes provam o enforcement pela entrada
real (``run_pipeline`` -> passo ``tool_id`` -> dispatcher do runner),
com gateway e autorizador preservados:

- PRE: segredo em argumento bloqueia antes do adapter
  (``hook_blocked``); risco ``intervention`` sem aprovação pede
  confirmação antes do adapter (``hook_confirmation_required``);
  chamada limpa e intervenção aprovada passam.
- POST: o hook pós-ação do registro default dispara só para
  ``device_optimization`` e o dispatcher emite ``tool_call``, então a
  semântica de falha POST é provada injetando um registro pela mesma
  costura da factory que o runner usa: block pós-ação retém o sucesso
  declarado (``hook_post_blocked``/``failed``) e avaliação POST que
  lança falha fechado (``hook_evaluation_failed``/``failed``), mesmo
  com o adapter já tendo executado.
"""

from datetime import datetime, timedelta, timezone

import yaml

from app.application.security.capability_authorizer import (
    CapabilityAuthorizer as LegacyCapabilityAuthorizer,
)
from app.core.nexus import nexus
from app.domain.orchestration.guarantee_hooks import (
    GuaranteeHook,
    HookDecision,
    HookPhase,
    HookRegistry,
    HookVerdict,
)
from app.multiagent.agent_config import AgentConfig
from app.runtime.pipeline_runner import _get_tool_dispatcher, run_pipeline
from app.runtime.toolbox import ToolAuthorizationDecision, ToolRegistry

# Formato de token GitHub montado em runtime: dispara o hook de segredo
# sem gravar um literal com cara de credencial no repositório.
FAKE_SECRET = "ghp_" + "A" * 36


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


class _RecordingAdapter:
    def __init__(self):
        self.calls = []

    def read(self, key):
        self.calls.append(("read", key))
        return {"key": key}

    def intervene(self, value):
        self.calls.append(("intervene", value))
        return {"done": value}


def _registry():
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


def _install_runner_doubles(monkeypatch, tmp_path, adapter):
    """Aponta registry/resolver/gateway do runner para doubles de teste.

    Só as bordas são substituídas (catálogo, resolução Nexus e config
    declarativa do agente); ``_get_tool_dispatcher``, o gateway real, o
    autorizador e os hooks são os de produção.
    """
    monkeypatch.chdir(tmp_path)
    monkeypatch.setenv(
        "JARVIS_TOOL_AUDIT_PATH", str(tmp_path / "tool_audit.jsonl")
    )
    registry = _registry()
    monkeypatch.setattr(
        ToolRegistry,
        "from_file",
        classmethod(lambda cls, path=None: registry),
    )
    authorizer = _Authorizer(
        allowlist={"sample_adapter"}, require_confirmation_for=set()
    )

    def fake_resolve(target_id, hint_path=None):
        if target_id == "sample_adapter":
            return adapter
        if target_id == "tool_authorization_policy":
            return authorizer
        return None

    monkeypatch.setattr(nexus, "resolve", fake_resolve)
    monkeypatch.setattr(
        "app.multiagent.agent_config.resolve_agent_config",
        lambda agent_id: AgentConfig(
            agent_id="mini-freellmapi-1",
            granted_tools=["sample.read", "sample.intervene"],
        ),
    )


def _write_pipeline(tmp_path, name, tool_id, arguments):
    cfg_dir = tmp_path / "config" / "pipelines"
    cfg_dir.mkdir(parents=True, exist_ok=True)
    (cfg_dir / f"{name}.yml").write_text(
        yaml.safe_dump(
            {
                "strict": False,
                "components": {
                    "step_one": {
                        "tool_id": tool_id,
                        "tool_version": "1.0.0",
                        "arguments": arguments,
                    }
                },
            }
        ),
        encoding="utf-8",
    )


def test_runner_dispatcher_carries_default_hooks_and_gateway(
    monkeypatch, tmp_path
):
    adapter = _RecordingAdapter()
    _install_runner_doubles(monkeypatch, tmp_path, adapter)

    dispatcher = _get_tool_dispatcher()

    assert dispatcher._gateway is not None
    assert dispatcher._guarantee_hooks is not None
    hook_names = {
        hook.name for hook in dispatcher._guarantee_hooks.hooks()
    }
    assert "no_secret_in_payload" in hook_names
    assert "risky_action_always_confirms" in hook_names


def test_secret_argument_blocked_pre_via_run_pipeline(monkeypatch, tmp_path):
    adapter = _RecordingAdapter()
    _install_runner_doubles(monkeypatch, tmp_path, adapter)
    _write_pipeline(tmp_path, "secret_step", "sample.read", {"key": FAKE_SECRET})

    result = run_pipeline("secret_step")

    tool_result = result["tool_results"]["step_one"]
    assert result["status"] == "partial"
    assert tool_result["success"] is False
    assert tool_result["status"] == "rejected"
    assert tool_result["error_code"] == "hook_blocked"
    assert FAKE_SECRET not in (tool_result["error_message"] or "")
    assert adapter.calls == []


def test_intervention_without_approval_requires_confirmation_pre(
    monkeypatch, tmp_path
):
    adapter = _RecordingAdapter()
    _install_runner_doubles(monkeypatch, tmp_path, adapter)
    _write_pipeline(
        tmp_path, "intervene_step", "sample.intervene", {"value": "x"}
    )

    result = run_pipeline(
        "intervene_step",
        tool_approvals={
            "sample.intervene": {"idempotency_key": "intervene-1"}
        },
    )

    tool_result = result["tool_results"]["step_one"]
    assert result["status"] == "partial"
    assert tool_result["success"] is False
    assert tool_result["error_code"] == "hook_confirmation_required"
    assert adapter.calls == []


def test_clean_read_passes_pre_and_post_via_run_pipeline(monkeypatch, tmp_path):
    adapter = _RecordingAdapter()
    _install_runner_doubles(monkeypatch, tmp_path, adapter)
    _write_pipeline(tmp_path, "clean_step", "sample.read", {"key": "status"})

    result = run_pipeline("clean_step")

    tool_result = result["tool_results"]["step_one"]
    assert result["status"] == "success"
    assert tool_result["success"] is True
    assert tool_result["output"] == {"key": "status"}
    assert adapter.calls == [("read", "status")]


def test_intervention_with_approval_passes_hooks_gateway_and_authorizer(
    monkeypatch, tmp_path
):
    adapter = _RecordingAdapter()
    _install_runner_doubles(monkeypatch, tmp_path, adapter)
    _write_pipeline(
        tmp_path, "approved_step", "sample.intervene", {"value": "x"}
    )

    result = run_pipeline(
        "approved_step",
        tool_approvals={
            "sample.intervene": {
                "approval_id": "approval-1",
                "idempotency_key": "intervene-approved-1",
            }
        },
    )

    tool_result = result["tool_results"]["step_one"]
    assert result["status"] == "success"
    assert tool_result["success"] is True
    assert adapter.calls == [("intervene", "x")]


def test_post_block_withholds_declared_success_via_run_pipeline(
    monkeypatch, tmp_path
):
    adapter = _RecordingAdapter()
    _install_runner_doubles(monkeypatch, tmp_path, adapter)
    post_block_registry = HookRegistry(
        [
            GuaranteeHook(
                name="post_block",
                phase=HookPhase.POST,
                convention="teste de semântica POST",
                check=lambda context, outcome: HookVerdict(
                    "post_block",
                    HookPhase.POST,
                    HookDecision.BLOCK,
                    "post_condition_missing",
                ),
            )
        ]
    )
    monkeypatch.setattr(
        "app.domain.orchestration.guarantee_hooks.default_guarantee_hooks",
        lambda audit_sink=None: post_block_registry,
    )
    _write_pipeline(tmp_path, "post_block_step", "sample.read", {"key": "k"})

    result = run_pipeline("post_block_step")

    tool_result = result["tool_results"]["step_one"]
    # O adapter executou (POST não desfaz efeito), mas o sucesso não é
    # declarado: pipeline parcial e saída retida.
    assert adapter.calls == [("read", "k")]
    assert result["status"] == "partial"
    assert tool_result["success"] is False
    assert tool_result["status"] == "failed"
    assert tool_result["error_code"] == "hook_post_blocked"
    assert not tool_result["output"]


def test_post_evaluation_failure_fails_closed_via_run_pipeline(
    monkeypatch, tmp_path
):
    adapter = _RecordingAdapter()
    _install_runner_doubles(monkeypatch, tmp_path, adapter)

    class _ExplodingPostRegistry:
        def evaluate_pre(self, context):
            return HookRegistry().evaluate_pre(context)

        def evaluate_post(self, context, outcome=None):
            raise RuntimeError("post evaluation exploded")

    monkeypatch.setattr(
        "app.domain.orchestration.guarantee_hooks.default_guarantee_hooks",
        lambda audit_sink=None: _ExplodingPostRegistry(),
    )
    _write_pipeline(tmp_path, "post_fail_step", "sample.read", {"key": "k"})

    result = run_pipeline("post_fail_step")

    tool_result = result["tool_results"]["step_one"]
    assert adapter.calls == [("read", "k")]
    assert result["status"] == "partial"
    assert tool_result["success"] is False
    assert tool_result["status"] == "failed"
    assert tool_result["error_code"] == "hook_evaluation_failed"
    assert not tool_result["output"]


def test_hooks_factory_failure_blocks_tool_call_fail_closed(
    monkeypatch, tmp_path
):
    """Registro de hooks que não constrói não libera nem derruba o pipeline."""
    adapter = _RecordingAdapter()
    _install_runner_doubles(monkeypatch, tmp_path, adapter)

    def exploding_factory(audit_sink=None):
        raise RuntimeError("hooks registry exploded")

    monkeypatch.setattr(
        "app.domain.orchestration.guarantee_hooks.default_guarantee_hooks",
        exploding_factory,
    )
    _write_pipeline(tmp_path, "hooks_down_step", "sample.read", {"key": "k"})

    result = run_pipeline("hooks_down_step")

    tool_result = result["tool_results"]["step_one"]
    assert result["status"] == "partial"
    assert tool_result["success"] is False
    assert tool_result["status"] == "rejected"
    assert tool_result["error_code"] == "hook_evaluation_failed"
    assert adapter.calls == []
