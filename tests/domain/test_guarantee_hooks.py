# -*- coding: utf-8 -*-
"""Testes dos hooks-garantia (fila C, fatia 2).

Cada convenção embutida: bloqueio real, caminho permitido passando,
hook falhando fechado e registro auditável sem segredo.
"""

import pytest

from app.domain.orchestration.guarantee_hooks import (
    CONVENTION_COVERAGE,
    ActionContext,
    GuaranteeHook,
    HookDecision,
    HookPhase,
    HookRegistry,
    HookVerdict,
    default_guarantee_hooks,
)

# Valor sintético com formato de credencial; não é segredo real.
FAKE_GITHUB_TOKEN = "ghp_" + "A" * 36


def evaluate(context):
    registry = default_guarantee_hooks()
    return registry, registry.evaluate_pre(context)


# --- sem segredo em log/commit/ledger ---------------------------------


@pytest.mark.parametrize("kind", ["ledger_write", "commit", "log_write", "tool_call"])
def test_secret_in_payload_blocks_every_kind(kind):
    registry, evaluation = evaluate(
        ActionContext(
            action="publish",
            kind=kind,
            payload_text=f"resultado ok, credencial {FAKE_GITHUB_TOKEN}",
        )
    )
    assert evaluation.decision is HookDecision.BLOCK
    assert evaluation.blocking[0].hook == "no_secret_in_payload"
    assert evaluation.blocking[0].reason == "secret_in_payload"
    # Registro auditável existe e nunca carrega o valor do segredo.
    records = registry.audit_records()
    assert len(records) == 1
    assert FAKE_GITHUB_TOKEN not in str(records[0].to_dict())
    assert FAKE_GITHUB_TOKEN not in evaluation.summary()


def test_secret_nested_in_arguments_blocks():
    _, evaluation = evaluate(
        ActionContext(
            action="tool.x",
            kind="tool_call",
            arguments={"nested": {"items": [f"Bearer {'b' * 24}"]}},
        )
    )
    assert evaluation.decision is HookDecision.BLOCK


def test_strict_assignment_blocks_ledger_but_not_tool_reference():
    # Ledger: atribuição de segredo com valor bloqueia.
    _, ledger_eval = evaluate(
        ActionContext(
            action="ledger",
            kind="ledger_write",
            payload_text="token: valor-sintetico-123",
        )
    )
    assert ledger_eval.decision is HookDecision.BLOCK
    # Tool call: campo "token" como referência (sem formato de
    # credencial) não bloqueia; credential_refs é gate do manifest.
    _, tool_eval = evaluate(
        ActionContext(
            action="tool.x",
            kind="tool_call",
            arguments={"token_ref": "vault://jarvis/worker"},
        )
    )
    assert tool_eval.decision is HookDecision.ALLOW


def test_clean_payload_passes():
    _, evaluation = evaluate(
        ActionContext(
            action="ledger",
            kind="ledger_write",
            payload_text="RESULT fatia 2: PR verde, merge registrado",
        )
    )
    assert evaluation.allowed


# --- merge só com CI verde e revisão registrada ------------------------


@pytest.mark.parametrize(
    "ci_green,review_recorded",
    [(False, False), (True, False), (False, True)],
)
def test_merge_without_full_evidence_blocks(ci_green, review_recorded):
    registry, evaluation = evaluate(
        ActionContext(
            action="merge pr",
            kind="merge",
            ci_green=ci_green,
            review_recorded=review_recorded,
        )
    )
    assert evaluation.decision is HookDecision.BLOCK
    assert evaluation.blocking[0].reason == "merge_evidence_missing"
    assert registry.audit_records()


def test_merge_with_green_ci_and_review_passes():
    _, evaluation = evaluate(
        ActionContext(
            action="merge pr",
            kind="merge",
            ci_green=True,
            review_recorded=True,
        )
    )
    assert evaluation.allowed


# --- nunca fechar rota antes de alternativa provada --------------------


def test_route_close_without_proven_alternative_blocks():
    _, evaluation = evaluate(
        ActionContext(action="close adb route", kind="route_close")
    )
    assert evaluation.decision is HookDecision.BLOCK
    assert evaluation.blocking[0].reason == "alternative_not_proven"


def test_route_close_with_proven_alternative_passes():
    _, evaluation = evaluate(
        ActionContext(
            action="close adb route",
            kind="route_close",
            alternative_proven=True,
        )
    )
    assert evaluation.allowed


# --- sem interromper vídeo/desenho em uso ------------------------------


def test_disruptive_action_during_media_blocks():
    registry, evaluation = evaluate(
        ActionContext(
            action="install apk",
            kind="device_action",
            media_in_use=True,
            disruptive=True,
        )
    )
    assert evaluation.decision is HookDecision.BLOCK
    assert evaluation.blocking[0].reason == "media_in_use"
    assert registry.audit_records()


def test_media_hook_allows_non_disruptive_and_explicit_order():
    _, background = evaluate(
        ActionContext(
            action="sync",
            kind="device_action",
            media_in_use=True,
            disruptive=False,
        )
    )
    assert background.allowed
    _, ordered = evaluate(
        ActionContext(
            action="install apk",
            kind="device_action",
            media_in_use=True,
            disruptive=True,
            confirmed=True,
        )
    )
    assert ordered.allowed


# --- ação de risco confirma sempre --------------------------------------


@pytest.mark.parametrize("risk", ["risky", "irreversible", "intervention"])
def test_risky_action_requires_confirmation(risk):
    registry, evaluation = evaluate(
        ActionContext(action="device.power", kind="device_action", risk=risk)
    )
    assert evaluation.decision is HookDecision.CONFIRM
    assert not evaluation.allowed
    assert (
        evaluation.blocking[0].reason
        == "risky_action_confirmation_required"
    )
    assert registry.audit_records()


def test_risky_action_confirmed_and_safe_action_pass():
    _, confirmed = evaluate(
        ActionContext(
            action="device.power",
            kind="device_action",
            risk="irreversible",
            confirmed=True,
        )
    )
    assert confirmed.allowed
    _, safe = evaluate(
        ActionContext(action="read status", kind="tool_call", risk="safe")
    )
    assert safe.allowed


# --- regressão obrigatória após otimização em aparelho (pós-ação) ------


def test_device_optimization_without_regression_blocks_completion():
    registry = default_guarantee_hooks()
    context = ActionContext(
        action="optimize buttons", kind="device_optimization"
    )
    evaluation = registry.evaluate_post(context, {"success": True})
    assert evaluation.decision is HookDecision.BLOCK
    assert evaluation.blocking[0].reason == "regression_evidence_missing"
    assert registry.audit_records()


def test_device_optimization_with_regression_evidence_passes():
    registry = default_guarantee_hooks()
    context = ActionContext(
        action="optimize buttons",
        kind="device_optimization",
        regression_evidence=("test-run:buttons-regression-20261227",),
    )
    assert registry.evaluate_post(context, {"success": True}).allowed
    # Evidência também pode vir no desfecho declarado pelo host.
    bare = ActionContext(action="optimize", kind="device_optimization")
    outcome = {"success": True, "regression_evidence": ["ci:regression"]}
    assert registry.evaluate_post(bare, outcome).allowed


# --- hook que quebra: falha fechada -------------------------------------


def _broken_hook(*, fail_closed=True):
    def check(_context, _outcome):
        raise RuntimeError("boom")

    return GuaranteeHook(
        name="broken",
        phase=HookPhase.PRE,
        convention="teste",
        check=check,
        fail_closed=fail_closed,
    )


def test_broken_hook_blocks_risky_action():
    registry = HookRegistry([_broken_hook(fail_closed=False)])
    evaluation = registry.evaluate_pre(
        ActionContext(action="x", risk="risky", confirmed=True)
    )
    assert evaluation.decision is HookDecision.BLOCK
    assert evaluation.blocking[0].reason == "hook_error_fail_closed"
    assert registry.audit_records()


def test_broken_fail_closed_hook_blocks_safe_action_too():
    registry = HookRegistry([_broken_hook(fail_closed=True)])
    evaluation = registry.evaluate_pre(ActionContext(action="x"))
    assert evaluation.decision is HookDecision.BLOCK
    assert registry.audit_records()


def test_broken_fail_open_hook_on_safe_action_is_recorded_not_silent():
    sink = []
    registry = HookRegistry(
        [_broken_hook(fail_closed=False)], audit_sink=sink.append
    )
    evaluation = registry.evaluate_pre(ActionContext(action="x"))
    assert evaluation.allowed
    # Degradação explícita nunca é silenciosa: fica no veredito.
    assert evaluation.verdicts[0].reason == "hook_error_fail_open_recorded"


def test_broken_trigger_fails_closed():
    def trigger(_context):
        raise ValueError("bad trigger")

    registry = HookRegistry(
        [
            GuaranteeHook(
                name="bad-trigger",
                phase=HookPhase.PRE,
                convention="teste",
                check=lambda c, o: HookVerdict(
                    "bad-trigger", HookPhase.PRE, HookDecision.ALLOW, "ok"
                ),
                trigger=trigger,
            )
        ]
    )
    evaluation = registry.evaluate_pre(ActionContext(action="x"))
    assert evaluation.decision is HookDecision.BLOCK
    assert registry.audit_records()


def test_audit_sink_failure_neither_releases_nor_erases():
    def bad_sink(_record):
        raise OSError("disk full")

    registry = default_guarantee_hooks(audit_sink=bad_sink)
    evaluation = registry.evaluate_pre(
        ActionContext(action="merge", kind="merge")
    )
    assert evaluation.decision is HookDecision.BLOCK
    assert len(registry.audit_records()) == 1


# --- registro e cobertura honesta ---------------------------------------


def test_duplicate_hook_registration_rejected():
    registry = default_guarantee_hooks()
    with pytest.raises(ValueError, match="already registered"):
        registry.register(registry.hooks(HookPhase.PRE)[0])


def test_block_beats_confirm_in_aggregation():
    # Risco + mídia em uso sem confirmação: block manda.
    _, evaluation = evaluate(
        ActionContext(
            action="reboot projector",
            kind="device_action",
            risk="risky",
            media_in_use=True,
            disruptive=True,
        )
    )
    assert evaluation.decision is HookDecision.BLOCK
    assert len(evaluation.blocking) == 2


def test_coverage_declares_every_convention_with_point_and_caveat():
    registry = default_guarantee_hooks()
    registered = {hook.name for hook in registry.hooks()}
    assert {entry.hook for entry in CONVENTION_COVERAGE} == registered
    for entry in CONVENTION_COVERAGE:
        assert entry.status in {"enforced", "registered_without_enforcement"}
        assert entry.enforcement_point.strip()
        assert entry.caveat.strip()
