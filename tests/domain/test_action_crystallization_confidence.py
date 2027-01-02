# -*- coding: utf-8 -*-
"""Fila C fatia 1: confiança, promoção, rebaixamento e quarentena.

Ciclo completo do método cristalizado (ADR-015): nasce com confiança
declarada por origem em escopo de aparelho, sobe só com sucesso
verificado por pós-condição, cai com falha, promove a global só com
evidência contada, rebaixa, quarentena sem apagar histórico e sai da
quarentena só por reparo ou liberação dele. Risco confirma sempre,
com qualquer confiança e escopo.
"""

import pytest

from app.domain.action_crystallization import (
    CONFIDENCE_POLICY_VERSION,
    INITIAL_CONFIDENCE,
    PROMOTION_MIN_SUCCESSES,
    QUARANTINE_CONSECUTIVE_FAILURES,
    CrystallizedMethod,
    MethodRegistry,
    MethodStep,
    crystallize,
    execute_method,
    promotion_eligible,
    record_failure,
    record_success,
    release_from_quarantine,
    repair,
)


def _method(**kwargs):
    kwargs.setdefault("name", "abrir youtube")
    kwargs.setdefault("request_text", "abrir o youtube")
    kwargs.setdefault("platform", "projector")
    kwargs.setdefault(
        "steps", [MethodStep("open_app", "package", "com.google.android.youtube.tv")]
    )
    kwargs.setdefault("postcondition", "youtube em primeiro plano")
    return crystallize(**kwargs)


def _succeed(method, times=1):
    for _ in range(times):
        result = execute_method(
            method, run_step=lambda s: True, check_condition=lambda c: True
        )
        assert result.status == "executed"
        method = result.method
    return method


def _fail(method, times=1):
    for _ in range(times):
        result = execute_method(
            method, run_step=lambda s: True, check_condition=lambda c: False
        )
        assert result.status == "postcondition_failed"
        method = result.method
    return method


# --- Nascimento por origem -------------------------------------------


def test_nasce_com_confianca_declarada_por_origem_em_escopo_de_aparelho():
    brain = _method()
    manual = _method(origin_kind="manual")
    confirmed = _method(confirmed_by_user=True)
    assert brain.origin_kind == "brain_trajectory"
    assert brain.confidence == INITIAL_CONFIDENCE["brain_trajectory"] == 0.50
    assert manual.confidence == INITIAL_CONFIDENCE["manual"] == 0.60
    assert confirmed.origin_kind == "user_confirmed"
    assert confirmed.confidence == INITIAL_CONFIDENCE["user_confirmed"] == 0.75
    for method in (brain, manual, confirmed):
        assert method.scope == "device"
        assert method.quarantined is False
        assert method.confidence_policy_version == CONFIDENCE_POLICY_VERSION
        assert [e.kind for e in method.history] == ["born"]
    # Nenhuma origem nasce global nem acima do limiar de promoção.
    assert not promotion_eligible(confirmed)


def test_origem_confirmada_sem_confirmacao_e_recusada():
    with pytest.raises(ValueError):
        _method(origin_kind="user_confirmed", confirmed_by_user=False)
    with pytest.raises(ValueError):
        _method(origin_kind="inventada")


def test_registro_antigo_sem_campos_novos_nasce_pela_origem():
    # Compatibilidade: método construído como na fatia 1 (sem
    # confiança/escopo) ganha a inicial da origem, nunca confiança
    # alta presumida.
    legacy = CrystallizedMethod(
        name="abrir youtube",
        intent_pattern="abrir o youtube",
        platform="projector",
        steps=(MethodStep("open_app", "package", "com.google.android.youtube.tv"),),
        postcondition="youtube em primeiro plano",
    )
    assert legacy.confidence == 0.50
    assert legacy.scope == "device"
    assert legacy.history == ()


# --- Subida e queda ---------------------------------------------------


def test_sucesso_verificado_sobe_confianca_sem_chegar_a_um():
    method = _succeed(_method())
    assert method.successes == 1
    assert method.confidence == pytest.approx(0.625)
    method = _succeed(method, times=20)
    assert method.confidence < 1.0
    assert [e.kind for e in method.history[:2]] == ["born", "success"]


def test_falha_derruba_confianca_mais_rapido_que_sucesso_sobe():
    method = _fail(_method())
    assert method.failures == 1
    assert method.consecutive_failures == 1
    assert method.confidence == pytest.approx(0.35)
    # Um sucesso depois não apaga a falha: volta a 0.5125, e o
    # histórico guarda os dois fatos na ordem.
    method = _succeed(method)
    assert method.consecutive_failures == 0
    assert method.confidence == pytest.approx(0.5125)
    assert [e.kind for e in method.history] == ["born", "failure", "success"]


def test_passo_falho_tambem_derruba_e_nao_conta_sucesso():
    result = execute_method(
        _method(), run_step=lambda s: False, check_condition=lambda c: True
    )
    assert result.status == "step_failed"
    assert result.method.failures == 1
    assert result.method.successes == 0
    assert result.method.confidence < 0.50


# --- Promoção: evidência contada, não só confiança --------------------


def test_promocao_exige_sucessos_contados_nao_so_confianca():
    # Confirmado por ele: 1 sucesso já passa do limiar de confiança
    # (0.75 -> 0.8125), mas escopo global exige evidência mínima.
    method = _succeed(_method(confirmed_by_user=True))
    assert method.confidence >= 0.80
    assert method.successes < PROMOTION_MIN_SUCCESSES
    assert method.scope == "device"
    assert not method.matches("abrir o youtube", "desktop")
    method = _succeed(method, times=PROMOTION_MIN_SUCCESSES - 1)
    assert method.successes == PROMOTION_MIN_SUCCESSES
    assert method.scope == "global"
    assert method.matches("abrir o youtube", "desktop")
    assert method.matches("abrir o youtube", "phone")
    # Plataforma de origem continua auditável após promover.
    assert method.platform == "projector"
    assert method.history[-1].kind == "promoted"


def test_trajetoria_do_cerebro_promove_so_apos_evidencia_completa():
    method = _succeed(_method(), times=PROMOTION_MIN_SUCCESSES - 1)
    assert method.scope == "device"
    method = _succeed(method)
    assert method.scope == "global"


def test_falha_consecutiva_bloqueia_promocao_mesmo_com_confianca_alta():
    method = _succeed(_method(confirmed_by_user=True), times=4)
    method = _fail(method)
    assert method.consecutive_failures == 1
    assert not promotion_eligible(method)
    assert method.scope == "device"


# --- Rebaixamento ------------------------------------------------------


def test_global_rebaixa_para_aparelho_apos_falha_sem_apagar_historico():
    method = _succeed(_method(), times=PROMOTION_MIN_SUCCESSES)
    assert method.scope == "global"
    history_before = method.history
    method = _fail(method)
    assert method.scope == "device"
    assert not method.matches("abrir o youtube", "desktop")
    assert method.matches("abrir o youtube", "projector")
    kinds = [e.kind for e in method.history]
    assert kinds[-2:] == ["failure", "demoted"]
    assert method.history[: len(history_before)] == history_before


# --- Quarentena --------------------------------------------------------


def test_quarentena_apos_falhas_repetidas_para_execucao_e_preserva_historico():
    method = _fail(_method(), times=QUARANTINE_CONSECUTIVE_FAILURES)
    assert method.quarantined is True
    assert method.quarantine_reason
    assert not method.matches("abrir o youtube", "projector")
    assert [e.kind for e in method.history][-1] == "quarantined"
    # Não executa, não pede confirmação, não mexe em contador:
    # sem execução não há evidência nova.
    ran = []
    result = execute_method(
        method,
        run_step=lambda s: ran.append(s) or True,
        check_condition=lambda c: True,
        confirmed=True,
    )
    assert result.status == "quarantined"
    assert ran == []
    assert result.method.failures == method.failures
    assert result.method.history == method.history


def test_duas_falhas_ainda_nao_quarentenam():
    method = _fail(_method(), times=QUARANTINE_CONSECUTIVE_FAILURES - 1)
    assert method.quarantined is False
    assert method.matches("abrir o youtube", "projector")


def test_saida_de_quarentena_por_reparo_gera_versao_nova_sem_herdar_confianca():
    method = _succeed(_method(), times=PROMOTION_MIN_SUCCESSES)
    assert method.scope == "global"
    method = _fail(method, times=QUARANTINE_CONSECUTIVE_FAILURES)
    assert method.quarantined is True
    repaired = repair(
        method,
        new_steps=[MethodStep("open_app", "intent", "youtube://home")],
        reason="tela do app mudou; alvo antigo sumiu",
    )
    assert repaired.version == method.version + 1
    assert repaired.quarantined is False
    assert repaired.scope == "device"  # global não se herda
    assert repaired.confidence == INITIAL_CONFIDENCE[repaired.origin_kind]
    assert repaired.successes == 0 and repaired.failures == 0
    # Histórico inteiro vai junto, incluindo promoção e quarentena.
    kinds = [e.kind for e in repaired.history]
    assert "promoted" in kinds and "quarantined" in kinds
    assert kinds[-1] == "repaired"
    assert repaired.matches("abrir o youtube", "projector")


def test_saida_de_quarentena_manual_exige_ele_e_motivo_e_nao_restaura_confianca():
    method = _fail(_method(), times=QUARANTINE_CONSECUTIVE_FAILURES)
    with pytest.raises(ValueError):
        release_from_quarantine(method, confirmed_by_user=False, reason="tenta de novo")
    with pytest.raises(ValueError):
        release_from_quarantine(method, confirmed_by_user=True, reason="  ")
    released = release_from_quarantine(
        method, confirmed_by_user=True, reason="app voltou apos atualizacao"
    )
    assert released.quarantined is False
    assert released.confidence == method.confidence  # sem perdão numérico
    assert released.history[-1].kind == "released"
    assert len(released.history) == len(method.history) + 1
    # Chance vigiada: uma nova falha re-quarentena na hora.
    assert _fail(released).quarantined is True
    with pytest.raises(ValueError):
        release_from_quarantine(released, confirmed_by_user=True, reason="de novo")


# --- Risco: confiança nunca substitui confirmação ----------------------


def test_risco_confirma_sempre_mesmo_global_com_confianca_maxima():
    method = _method(
        name="apagar gravacao",
        request_text="apagar a gravacao",
        steps=[MethodStep("click", "ui_label", "Excluir")],
        postcondition="gravacao ausente",
        risk="irreversible",
        confirmed_by_user=True,
    )
    # Execuções confirmadas acumulam evidência e promovem a global.
    for _ in range(PROMOTION_MIN_SUCCESSES + 5):
        result = execute_method(
            method,
            run_step=lambda s: True,
            check_condition=lambda c: True,
            confirmed=True,
        )
        assert result.status == "executed"
        method = result.method
    assert method.scope == "global"
    assert method.confidence > 0.95
    assert method.requires_confirmation is True
    # Sem confirmação dele, não executa — confiança não autoriza.
    ran = []
    result = execute_method(
        method,
        run_step=lambda s: ran.append(s) or True,
        check_condition=lambda c: True,
        confirmed=False,
    )
    assert result.status == "needs_confirmation"
    assert ran == []
    # Pedir confirmação não é evidência: nada muda.
    assert result.method.confidence == method.confidence
    assert result.method.successes == method.successes
    assert result.method.history == method.history


def test_risco_sem_confirmacao_nasce_inativo_mesmo_confirmado_depois():
    method = _method(risk="risky")
    assert method.active is False
    assert method.confidence == 0.50


# --- Registro ----------------------------------------------------------


def test_registro_grava_estado_sem_duplicar_e_quarentena_some_do_find():
    registry = MethodRegistry()
    method = _method()
    registry.add(method)
    method = _succeed(method, times=PROMOTION_MIN_SUCCESSES)
    registry.record(method)
    assert len(registry.versions("abrir o youtube", "projector")) == 1
    assert registry.find("abrir o youtube", "desktop").scope == "global"
    method = _fail(method, times=QUARANTINE_CONSECUTIVE_FAILURES)
    registry.record(method)
    assert registry.find("abrir o youtube", "projector") is None
    # Some da execução, não da auditoria.
    versions = registry.versions("abrir o youtube", "projector")
    assert len(versions) == 1
    assert versions[0].quarantined is True
    assert versions[0].history


def test_rollback_nao_libera_quarentena_nem_restaura_confianca():
    registry = MethodRegistry()
    v1 = _fail(_method(), times=QUARANTINE_CONSECUTIVE_FAILURES)
    registry.add(v1)
    v2 = repair(
        v1,
        new_steps=[MethodStep("open_app", "intent", "youtube://home")],
        reason="alvo mudou",
    )
    registry.add(v2)
    rolled = registry.rollback("abrir o youtube", "projector", to_version=1)
    assert rolled.quarantined is True
    assert rolled.confidence == v1.confidence
    assert registry.find("abrir o youtube", "projector") is None


def test_global_forjado_sem_evidencia_e_certeza_absoluta_sao_recusados():
    base = dict(
        name="abrir youtube",
        intent_pattern="abrir o youtube",
        platform="projector",
        steps=(MethodStep("open_app", "package", "com.google.android.youtube.tv"),),
        postcondition="youtube em primeiro plano",
    )
    with pytest.raises(ValueError):
        CrystallizedMethod(**base, scope="global", confidence=0.99, successes=0)
    with pytest.raises(ValueError):
        CrystallizedMethod(**base, confidence=1.0)
    with pytest.raises(ValueError):
        CrystallizedMethod(**base, confidence=1.5)


def test_record_direto_respeita_as_mesmas_regras():
    method = record_success(_method())
    assert method.confidence == pytest.approx(0.625)
    method = record_failure(method, "pos-condicao nao confirmou")
    assert method.confidence == pytest.approx(0.4375)
    assert method.history[-1].detail == "pos-condicao nao confirmou"
