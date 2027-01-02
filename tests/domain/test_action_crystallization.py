# -*- coding: utf-8 -*-
"""Cristalização de ação: primeira vez raciocina, depois método automático."""

import pytest

from app.domain.action_crystallization import (
    CrystallizedMethod,
    MethodRegistry,
    MethodStep,
    crystallize,
    execute_method,
    normalize_intent,
    repair,
)


def _youtube_method(**kwargs):
    return crystallize(
        name="abrir youtube",
        request_text="Abrir o YouTube!",
        platform="projector",
        steps=[MethodStep("open_app", "package", "com.google.android.youtube.tv")],
        postcondition="youtube em primeiro plano",
        origin="trajetoria voz 2026-12-26",
        **kwargs,
    )


def test_normalizacao_casa_maiuscula_acento_pontuacao():
    assert normalize_intent("Abrir o YouTube!") == "abrir o youtube"
    assert _youtube_method().matches("ABRIR O YOUTUBE", "projector")
    assert not _youtube_method().matches("abrir o youtube", "desktop")


def test_segunda_vez_executa_sem_modelo_e_confere_pos_condicao():
    method = _youtube_method()
    result = execute_method(
        method,
        run_step=lambda step: True,
        check_condition=lambda cond: cond == "youtube em primeiro plano",
    )
    assert result.status == "executed"
    assert result.model_called is False
    assert result.method.successes == 1


def test_pos_condicao_falha_escala_para_reparo_sem_repetir():
    result = execute_method(
        _youtube_method(),
        run_step=lambda step: True,
        check_condition=lambda cond: False,
    )
    assert result.status == "postcondition_failed"
    assert result.method.failures == 1
    assert "repar" in result.detail


def test_risco_so_ativa_e_executa_com_confirmacao():
    method = crystallize(
        name="apagar gravacao",
        request_text="apagar a gravacao",
        platform="projector",
        steps=[MethodStep("click", "ui_label", "Excluir")],
        postcondition="gravacao ausente",
        risk="irreversible",
    )
    assert method.active is False
    confirmed = crystallize(
        name="apagar gravacao",
        request_text="apagar a gravacao",
        platform="projector",
        steps=[MethodStep("click", "ui_label", "Excluir")],
        postcondition="gravacao ausente",
        risk="irreversible",
        confirmed_by_user=True,
    )
    result = execute_method(
        confirmed, run_step=lambda s: True, check_condition=lambda c: True
    )
    assert result.status == "needs_confirmation"


def test_nunca_cristaliza_segredo_login_ou_cpf():
    with pytest.raises(ValueError):
        MethodStep("type", "ui_id", "campo", params={"texto": "minha senha 123"})
    with pytest.raises(ValueError):
        crystallize(
            name="entrar",
            request_text="entrar na conta",
            platform="phone",
            steps=[MethodStep("click", "ui_label", "Entrar")],
            postcondition="logado",
            origin="login com conta do usuario",
        )


def test_coordenada_crua_sem_verificacao_recusada():
    with pytest.raises(ValueError):
        MethodStep("click", "coordinate_verified", "512,300")
    step = MethodStep("click", "coordinate_verified", "512,300", verify="menu aberto")
    assert step.verify


def test_reparo_gera_nova_versao_com_motivo_e_rollback():
    registry = MethodRegistry()
    v1 = _youtube_method()
    registry.add(v1)
    v2 = repair(
        v1,
        new_steps=[MethodStep("open_app", "intent", "youtube://home")],
        reason="pacote mudou apos atualizacao do app",
    )
    registry.add(v2)
    assert registry.find("abrir o youtube", "projector").version == 2
    assert v2.last_repair_reason
    rolled = registry.rollback("abrir o youtube", "projector", to_version=1)
    assert rolled.version == 1
    assert registry.find("abrir o youtube", "projector").version == 1
    assert len(registry.versions("abrir o youtube", "projector")) == 2
