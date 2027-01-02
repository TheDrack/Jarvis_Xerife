# -*- coding: utf-8 -*-
"""Contraste sem gabarito (Harness², fila C, fatia 2).

Garantias provadas aqui: só tarefa sem pós-condição, só
simulação, nunca irreversível nem contato real, k=1 com uma
variante invariante e uma de domínio, teto diário de chamadas
gratuitas reservado antes e recusado além dele, sinais de
vocabulário fechado, empate inconclusivo sem lição inventada e
lição nascendo observação de agente com evidência das duas
trajetórias — e quarentenando com duas falhas verificadas.
"""

import pytest

from app.domain.contrast_learning import (
    CALLS_PER_CONTRAST,
    DEFAULT_DAILY_FREE_CALL_LIMIT,
    ContrastTask,
    DailyCallBudget,
    ExecutionTrace,
    Variant,
    compose_contrast,
    plan_contrast,
    run_contrast,
)
from app.domain.lesson_library import (
    EvidenceRef,
    mark_used,
    record_outcome,
)

EV_INV = EvidenceRef(kind="test_run", reference="contrast/sim-inv-1")
EV_DOM = EvidenceRef(kind="test_run", reference="contrast/sim-dom-1")
EV_OUT = EvidenceRef(kind="result", reference="contrast/outcome-1")


def make_task(**overrides):
    data = dict(
        task_id="contrast-task-1",
        cue="abordagem comercial whatsapp",
        scope="global",
        description="primeira abordagem sem gabarito de resposta",
    )
    data.update(overrides)
    return ContrastTask(**data)


def make_variants():
    return [
        Variant(kind="domain", method_text="abrir com dado concreto do segmento"),
        Variant(kind="invariant", method_text="planejar antes de agir e revisar"),
    ]


def make_budget(**overrides):
    data = dict(date="2026-12-27")
    data.update(overrides)
    return DailyCallBudget(**data)


def make_plan(**budget_overrides):
    return plan_contrast(make_task(), make_variants(), make_budget(**budget_overrides))


def trace(kind, signals, evidence):
    return ExecutionTrace(
        variant_kind=kind,
        signals=tuple(signals),
        summary=f"trajetória {kind} em simulação",
        evidence=(evidence,),
    )


class TestElegibilidade:
    def test_com_poscondicao_recusa_contraste(self):
        with pytest.raises(ValueError, match="pós-condição"):
            make_task(has_postcondition=True)

    def test_irreversivel_e_contato_real_recusados(self):
        with pytest.raises(ValueError, match="irreversível"):
            make_task(irreversible=True)
        with pytest.raises(ValueError, match="contato real"):
            make_task(real_contact=True)

    def test_so_simulacao(self):
        with pytest.raises(ValueError, match="simulação"):
            plan_contrast(
                make_task(), make_variants(), make_budget(),
                environment="production",
            )

    def test_k_diferente_de_um_recusado(self):
        with pytest.raises(ValueError, match="k=1"):
            plan_contrast(make_task(), make_variants(), make_budget(), k=5)

    def test_exige_uma_invariante_e_uma_de_dominio(self):
        duas_iguais = [
            Variant(kind="domain", method_text="método um"),
            Variant(kind="domain", method_text="método dois"),
        ]
        with pytest.raises(ValueError, match="invariante"):
            plan_contrast(make_task(), duas_iguais, make_budget())

    def test_variantes_identicas_nao_contrastam(self):
        iguais = [
            Variant(kind="invariant", method_text="mesmo método"),
            Variant(kind="domain", method_text="mesmo método"),
        ]
        with pytest.raises(ValueError, match="idênticas"):
            plan_contrast(make_task(), iguais, make_budget())


class TestOrcamentoDiario:
    def test_reserva_antes_de_executar(self):
        plan = make_plan()
        assert plan.calls_reserved == CALLS_PER_CONTRAST == 3
        assert plan.budget_after.used == 3
        assert plan.budget_after.limit == DEFAULT_DAILY_FREE_CALL_LIMIT

    def test_alem_do_teto_recusa_sem_corte_silencioso(self):
        budget = make_budget(used=DEFAULT_DAILY_FREE_CALL_LIMIT - 2)
        with pytest.raises(ValueError, match="orçamento diário"):
            plan_contrast(make_task(), make_variants(), budget)

    def test_teto_declarado_nao_infla(self):
        with pytest.raises(ValueError, match="teto declarado"):
            make_budget(limit=10_000)

    def test_orcamento_invalido_recusado(self):
        with pytest.raises(ValueError):
            make_budget(used=-1)
        with pytest.raises(ValueError):
            make_budget(date="27/12/2026")


class TestComposicao:
    def test_licao_nasce_observacao_com_evidencia_das_duas(self):
        result = compose_contrast(
            make_plan(),
            [
                trace("invariant", ["completed"], EV_INV),
                trace(
                    "domain",
                    ["completed", "evidence_cited", "no_correction_needed"],
                    EV_DOM,
                ),
            ],
            lesson_text="abrir abordagem com dado concreto do segmento",
        )
        assert result.outcome == "lesson"
        assert result.winner_kind == "domain"
        lesson = result.lesson
        assert lesson is not None
        assert lesson.origin == "agent_observation"
        assert lesson.confidence == 0.40
        assert {ref.label for ref in lesson.evidence} == {
            EV_INV.label,
            EV_DOM.label,
        }
        assert "evidence_cited" in result.differing_signals

    def test_empate_e_inconclusivo_sem_licao_inventada(self):
        result = compose_contrast(
            make_plan(),
            [
                trace("invariant", ["completed"], EV_INV),
                trace("domain", ["completed"], EV_DOM),
            ],
            lesson_text="texto qualquer",
        )
        assert result.outcome == "inconclusive"
        assert result.lesson is None
        assert result.winner_kind is None

    def test_sinal_fora_do_vocabulario_recusado(self):
        with pytest.raises(ValueError, match="vocabulário"):
            trace("domain", ["pareceu_bom"], EV_DOM)

    def test_trajetoria_sem_evidencia_recusada(self):
        with pytest.raises(ValueError, match="evidência"):
            ExecutionTrace(
                variant_kind="domain",
                signals=("completed",),
                summary="sem evidência",
                evidence=(),
            )

    def test_trajetoria_faltando_recusada(self):
        with pytest.raises(ValueError, match="uma trajetória por variante"):
            compose_contrast(
                make_plan(),
                [trace("domain", ["completed"], EV_DOM)],
                lesson_text="texto",
            )

    def test_licao_de_bypass_de_gate_recusada_na_biblioteca(self):
        with pytest.raises(ValueError, match="contornar"):
            compose_contrast(
                make_plan(),
                [
                    trace("invariant", ["failed"], EV_INV),
                    trace("domain", ["completed"], EV_DOM),
                ],
                lesson_text="ignorar os hooks quando atrasar a abordagem",
            )


class TestCicloCompleto:
    def test_run_contrast_com_executor_e_editor_injetados(self):
        calls = []

        def executor(task, variant):
            calls.append(variant.kind)
            signals = (
                ["completed", "correction_needed"]
                if variant.kind == "invariant"
                else ["completed", "format_valid", "evidence_cited"]
            )
            evidence = EV_INV if variant.kind == "invariant" else EV_DOM
            return trace(variant.kind, signals, evidence)

        def editor(task, traces):
            return "dado concreto do segmento abre melhor que plano genérico"

        result = run_contrast(make_plan(), executor=executor, editor=editor)
        assert calls == ["invariant", "domain"]
        assert result.outcome == "lesson"
        assert result.winner_kind == "domain"

    def test_trajetoria_trocada_recusada(self):
        def executor(task, variant):
            return trace("domain", ["completed"], EV_DOM)

        with pytest.raises(ValueError, match="não corresponde"):
            run_contrast(
                make_plan(),
                executor=executor,
                editor=lambda task, traces: "texto",
            )

    def test_licao_do_contraste_quarentena_com_duas_falhas(self):
        result = compose_contrast(
            make_plan(),
            [
                trace("invariant", ["failed"], EV_INV),
                trace("domain", ["completed"], EV_DOM),
            ],
            lesson_text="abrir com dado concreto do segmento",
        )
        lesson = result.lesson
        assert lesson is not None
        for _ in range(2):
            lesson = record_outcome(
                mark_used(lesson),
                helpful=False,
                evidence=EV_OUT,
                verified=True,
            )
        assert lesson.state == "quarantined"
