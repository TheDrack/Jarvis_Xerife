"""Self-funding loop: research -> evaluation -> decision -> experiment
-> accounting, with hard user gates and no network."""
from __future__ import annotations

from datetime import datetime, timedelta, timezone
from pathlib import Path

import pytest

from app.domain.self_funding import (
    CatalogResearchSource,
    MonetizationIdea,
    SelfFundingStore,
    accounting,
    evaluate_idea,
    health,
    record_ledger,
    record_metrics,
    render_report,
    run_cycle,
)

NOW = datetime(2026, 12, 14, 21, 30, tzinfo=timezone.utc)
ROOT = Path(__file__).resolve().parents[2]


class FakeSource:
    def __init__(self, ideas):
        self.ideas = ideas

    def research(self, topics):
        yield from self.ideas


def good_idea(**overrides):
    data = dict(
        title="Lista recorrente por segmento",
        summary="Assinatura mensal de lista fresca.",
        effort=3, cost_brl=0, days_to_first_revenue=21,
        capability_fit=9, legal_risk=1,
    )
    data.update(overrides)
    return MonetizationIdea(**data)


def test_gate_blocked_idea_is_proposal_never_experiment_execution():
    idea = good_idea(title="API paga", requires_account=True, requires_cnpj=True)
    evaluation = evaluate_idea(idea, now=NOW)
    assert evaluation.decision == "propor"
    assert any("gate" in r for r in evaluation.rationale)


def test_cost_and_dispatch_hit_gates():
    assert evaluate_idea(good_idea(cost_brl=100), now=NOW).decision == "propor"
    assert evaluate_idea(good_idea(requires_dispatch=True), now=NOW).decision == "propor"


def test_high_legal_risk_is_discarded():
    assert evaluate_idea(good_idea(legal_risk=9), now=NOW).decision == "descartar"


def test_zero_cost_high_fit_idea_is_tested():
    evaluation = evaluate_idea(good_idea(), now=NOW)
    assert evaluation.decision == "testar"
    assert evaluation.score >= 55


def test_cycle_end_to_end_with_fake_source(tmp_path):
    store = SelfFundingStore(tmp_path / "store.jsonl")
    source = FakeSource([
        good_idea(),
        good_idea(title="API paga", requires_account=True),
        good_idea(title="Spam em massa", legal_risk=10),
    ])
    result = run_cycle(store, source, topics=["dados B2B"], now=NOW)

    decisions = {e["title"]: e["decision"] for e in result["evaluations"]}
    assert decisions == {
        "Lista recorrente por segmento": "testar",
        "API paga": "propor",
        "Spam em massa": "descartar",
    }
    experiments = store.experiments()
    # Prospecto is experiment #1 and always visible to the loop.
    assert experiments["exp-prospecto"]["status"] == "ativo"
    statuses = {e["title"]: e["status"] for e in experiments.values()}
    assert statuses["Lista recorrente por segmento"] == "ativo"
    assert statuses["API paga"] == "proposto"
    assert "Spam em massa" not in statuses
    assert store.last_run_at() == NOW
    assert health(store, now=NOW)["idle"] is False


def test_cycle_dedup_and_discarded_reopen_only_with_new_fact(tmp_path):
    store = SelfFundingStore(tmp_path / "store.jsonl")
    weak = good_idea(title="Ideia fraca", capability_fit=1, effort=10,
                     days_to_first_revenue=120)
    run_cycle(store, FakeSource([weak]), now=NOW)
    assert store.evaluated_idea_ids()[weak.id] == "descartar"

    # Same idea again: skipped, not re-evaluated.
    result = run_cycle(store, FakeSource([weak]), now=NOW)
    assert result["evaluations"] == []
    assert result["skipped_duplicates"] == ["Ideia fraca"]

    # With a new fact it reopens.
    reopened = good_idea(title="Ideia fraca", new_fact=True)
    result = run_cycle(store, FakeSource([reopened]), now=NOW)
    assert len(result["evaluations"]) == 1
    assert result["evaluations"][0]["decision"] == "testar"


def test_cycle_caps_ideas_per_cycle(tmp_path):
    store = SelfFundingStore(tmp_path / "store.jsonl")
    ideas = [good_idea(title=f"Ideia {i}") for i in range(9)]
    result = run_cycle(store, FakeSource(ideas), now=NOW, max_ideas=5)
    assert len(result["evaluations"]) == 5


def test_accounting_and_report(tmp_path):
    store = SelfFundingStore(tmp_path / "store.jsonl")
    run_cycle(store, FakeSource([good_idea()]), now=NOW)
    record_ledger(store, "receita", 99.0, "primeira venda Prospecto",
                  experiment_id="exp-prospecto", now=NOW)
    record_ledger(store, "custo_evitado", 50.0, "validador não contratado", now=NOW)
    record_metrics(store, "exp-prospecto",
                   {"contatos_whatsapp": 10, "vendas": 1, "receita_brl": 99.0},
                   now=NOW)

    acc = accounting(store)
    assert acc["receita_brl"] == 99.0
    assert acc["saldo_para_ferramentas_brl"] == 99.0
    assert acc["meta_percentual"] == 9.9
    assert acc["receita_por_experimento"] == {"exp-prospecto": 99.0}

    report = render_report(store, now=NOW)
    assert "R$ 99.00" in report
    assert "Jarvis Prospecto" in report
    assert "contatos_whatsapp=10" in report


def test_ledger_rejects_invalid_kind_and_negative_amount(tmp_path):
    store = SelfFundingStore(tmp_path / "store.jsonl")
    with pytest.raises(ValueError):
        record_ledger(store, "emprestimo", 10.0, "x", now=NOW)
    with pytest.raises(ValueError):
        record_ledger(store, "receita", -1.0, "x", now=NOW)


def test_health_alerts_when_idle(tmp_path):
    store = SelfFundingStore(tmp_path / "store.jsonl")
    assert health(store, now=NOW)["idle"] is True
    run_cycle(store, FakeSource([]), now=NOW)
    later = NOW + timedelta(days=11)
    state = health(store, now=later)
    assert state["idle"] is True
    assert state["idle_alert"]


def test_seed_catalog_evaluates_without_gates_bypass(tmp_path):
    catalog = ROOT / "config" / "self_funding" / "research_catalog.json"
    source = CatalogResearchSource(catalog)
    assert source.topics()
    store = SelfFundingStore(tmp_path / "store.jsonl")
    result = run_cycle(store, source, topics=source.topics(), now=NOW,
                       max_ideas=10)
    decisions = {e["title"]: e["decision"] for e in result["evaluations"]}
    # Gate-blocked seeds must be proposals, never active experiments.
    for title, decision in decisions.items():
        if "API pública" in title or "Premium" in title or "afiliado" in title:
            assert decision == "propor", title
    active = [e for e in store.experiments().values() if e["status"] == "ativo"]
    assert any(e["id"] == "exp-prospecto" for e in active)


def test_evidence_facts_are_recorded_in_rationale():
    idea = good_idea(evidence=["demanda visível nas empresas contatadas", "  "])
    evaluation = evaluate_idea(idea, now=NOW)
    assert any(
        r == "evidência: demanda visível nas empresas contatadas"
        for r in evaluation.rationale
    )


def test_designed_experiment_overrides_generic_defaults(tmp_path):
    idea = good_idea(experiment={
        "hypothesis": "Hipótese desenhada.",
        "metric": "receita_brl",
        "days": 14,
        "kill_criterion": "matar assim",
        "scale_criterion": "escalar assim",
    })
    store = SelfFundingStore(tmp_path / "store.jsonl")
    run_cycle(store, FakeSource([idea]), now=NOW)
    exp = store.experiments()[f"exp-{idea.id.removeprefix('idea-')}"]
    assert exp["hypothesis"] == "Hipótese desenhada."
    assert exp["kill_criterion"] == "matar assim"
    assert exp["deadline"] == (NOW + timedelta(days=14)).isoformat()


def test_malformed_experiment_design_falls_back_safely(tmp_path):
    idea = good_idea(experiment={"days": "muitos", "hypothesis": 42})
    store = SelfFundingStore(tmp_path / "store.jsonl")
    run_cycle(store, FakeSource([idea]), now=NOW)
    exp = store.experiments()[f"exp-{idea.id.removeprefix('idea-')}"]
    assert exp["deadline"] == (NOW + timedelta(days=30)).isoformat()
    assert exp["hypothesis"] == idea.summary


def test_new_fronts_catalog_scores_and_gates(tmp_path):
    catalog = ROOT / "config" / "self_funding" / "research_catalog.json"
    source = CatalogResearchSource(catalog)
    store = SelfFundingStore(tmp_path / "store.jsonl")
    result = run_cycle(store, source, topics=source.topics(), now=NOW,
                       max_ideas=20)
    by_title = {e["title"]: e for e in result["evaluations"]}
    expected = {
        "Relatório de mercado local por segmento (PDF)": (87, "testar"),
        "Atendente de WhatsApp com IA para empresa local (instalação + mensalidade)": (77, "testar"),
        "Monitoramento de concorrente/CNPJ por assinatura": (68, "testar"),
        "Automação sob medida para escritório (serviço)": (64, "testar"),
        "Templates e skills de agente para desenvolvedores": (69, "propor"),
        "Conteúdo técnico com afiliado (dev/IA)": (55, "propor"),
    }
    for title, (score, decision) in expected.items():
        assert by_title[title]["score"] == score, title
        assert by_title[title]["decision"] == decision, title
        assert any(r.startswith("evidência:") for r in by_title[title]["rationale"])
    experiments = {e["title"]: e for e in store.experiments().values()}
    # Gate-blocked fronts are proposals, never active experiments.
    assert experiments["Templates e skills de agente para desenvolvedores"]["status"] == "proposto"
    assert experiments["Conteúdo técnico com afiliado (dev/IA)"]["status"] == "proposto"
    assert experiments["Relatório de mercado local por segmento (PDF)"]["status"] == "ativo"
