"""Value-first template, D1/D3/D7 follow-up queue, decisor prioritization."""

from __future__ import annotations

import json
import subprocess
import sys
from datetime import date
from pathlib import Path

from app.application.prospecting.followup import (
    ContactRecord,
    DecisorClass,
    classify_decisor,
    due_followups,
)
from app.application.prospecting.value_first import (
    TEMPLATE_APROVADO_V1,
    TEMPLATE_VALOR_PRIMEIRO_V1,
    SegmentInsight,
    draft_value_first_message,
    insight_from_rows,
    load_insights_csv,
)

REPO_ROOT = Path(__file__).resolve().parents[2]
FALLBACK = "mensagem do template aprovado"


def insight(**overrides) -> SegmentInsight:
    data = dict(
        segment_label="construção civil",
        region_label="na Grande Florianópolis",
        active_total=24622,
        opened_recent=2525,
        recent_since=date(2026, 5, 1),
        source_ref="receita_cnpj_duckdb competencia 2026-11",
    )
    data.update(overrides)
    return SegmentInsight(**data)


def draft(value):
    return draft_value_first_message(
        company_name="EMPRESA EXEMPLO",
        sender_name="Jarvis",
        sender_business="Jarvis Prospecto",
        sample_leads=10,
        insight=value,
        fallback_message=FALLBACK,
    )


def test_value_first_states_sourced_number():
    message, template_id = draft(insight())
    assert template_id == TEMPLATE_VALOR_PRIMEIRO_V1
    assert "24.622 empresas de construção civil ativas na Grande Florianópolis" in message
    assert "2.525 delas abriram desde maio de 2026" in message
    assert "Receita Federal" in message
    assert "amostra com 10" in message


def test_value_first_falls_back_without_data():
    for value in (None, insight(active_total=0, opened_recent=0),
                  insight(active_total=10, opened_recent=3),
                  insight(active_total=100, opened_recent=200)):
        message, template_id = draft(value)
        assert (message, template_id) == (FALLBACK, TEMPLATE_APROVADO_V1)


def test_insight_from_rows_counts_only_active_segment_region():
    rows = [
        {"cnae_principal": "4120400", "city": "FLORIANOPOLIS",
         "situacao_cadastral": "02", "data_inicio_atividade": "20260601"},
        {"cnae_principal": "4292800", "city": "São José",
         "situacao_cadastral": "02", "data_inicio_atividade": "20200101"},
        {"cnae_principal": "4120400", "city": "FLORIANOPOLIS",
         "situacao_cadastral": "08", "data_inicio_atividade": "20260601"},  # baixada
        {"cnae_principal": "6920601", "city": "FLORIANOPOLIS",
         "situacao_cadastral": "02", "data_inicio_atividade": "20260601"},  # outro segmento
        {"cnae_principal": "4120400", "city": "JOINVILLE",
         "situacao_cadastral": "02", "data_inicio_atividade": "20260601"},  # fora da região
        {"cnae_principal": "4120400", "city": "PALHOCA",
         "situacao_cadastral": "02", "data_inicio_atividade": ""},  # sem data: ativa, não recente
    ]
    result = insight_from_rows(
        rows,
        segment_label="construção civil",
        region_label="na Grande Florianópolis",
        cnae_prefixes=("41", "42", "43"),
        cities=("Florianópolis", "São José", "Palhoça", "Biguaçu"),
        recent_since=date(2026, 5, 1),
        source_ref="fake",
    )
    assert result is not None
    assert (result.active_total, result.opened_recent) == (3, 1)
    assert insight_from_rows([], segment_label="x", region_label="y",
                             cnae_prefixes=("41",), cities=("Florianópolis",),
                             recent_since=date(2026, 5, 1), source_ref="fake") is None


def test_load_insights_csv(tmp_path):
    path = tmp_path / "insights.csv"
    path.write_text(
        "segment_key,segment_label,region_label,active_total,opened_recent,recent_since,source_ref\n"
        "construcao,construção civil,na Grande Florianópolis,24622,2525,2026-05-01,receita 2026-11\n",
        encoding="utf-8",
    )
    loaded = load_insights_csv(path)
    assert loaded["construcao"].active_total == 24622


def record(company, first, **overrides) -> ContactRecord:
    data = dict(company=company, destination="+5548999990000",
                first_contact_date=first, whatsapp_confirmed=True)
    data.update(overrides)
    return ContactRecord(**data)


def test_followup_due_stages_and_business_day():
    # First contact Friday 2026-12-11: D1 due Monday 2026-12-14.
    queue = due_followups([record("A", date(2026, 12, 11))], today=date(2026, 12, 14))
    assert [(q.stage, q.due_date) for q in queue] == [("D1", date(2026, 12, 14))]
    assert queue[0].counts_toward_daily_new_limit is False
    # Not yet due.
    assert due_followups([record("A", date(2026, 12, 14))], today=date(2026, 12, 14)) == ()
    # D1 sent, D3 arrives; overdue collapses to latest stage only.
    queue = due_followups(
        [record("A", date(2026, 12, 1), followups_sent=("D1",))],
        today=date(2026, 12, 14),
    )
    assert [q.stage for q in queue] == ["D7"]
    # Cadence exhausted.
    assert due_followups(
        [record("A", date(2026, 12, 1), followups_sent=("D1", "D3", "D7"))],
        today=date(2026, 12, 14),
    ) == ()


def test_followup_exclusions():
    today = date(2026, 12, 14)
    records = [
        record("OPT", date(2026, 12, 1), opt_out=True),
        record("NEG", date(2026, 12, 1), negative_reply=True),
        record("FECHOU", date(2026, 12, 1), closed=True),
        record("SEMWA", date(2026, 12, 1), whatsapp_confirmed=False),
        record("OK", date(2026, 12, 1)),
    ]
    assert [q.company for q in due_followups(records, today=today)] == ["OK"]


def test_decisor_classification_and_queue_order():
    assert classify_decisor(["menu automatico"]) is DecisorClass.MENU_ATENDENTE
    assert classify_decisor(["atendente IA da Meta"]) is DecisorClass.MENU_ATENDENTE
    assert classify_decisor(["perfil correto", "menu automatico"]) is DecisorClass.MENU_ATENDENTE
    assert classify_decisor(["perfil com foto, parece contato certo"]) is DecisorClass.PROVAVEL_DONO
    assert classify_decisor([]) is DecisorClass.DESCONHECIDO
    assert classify_decisor(["mensagem enviada"]) is DecisorClass.DESCONHECIDO

    today = date(2026, 12, 14)
    records = [
        record("MENU", date(2026, 12, 11), signals=("menu automatico",)),
        record("DONO", date(2026, 12, 11), signals=("perfil correto",)),
        record("SEM SINAL", date(2026, 12, 11)),
    ]
    assert [q.company for q in due_followups(records, today=today)] == [
        "DONO", "SEM SINAL", "MENU",
    ]


def test_followup_draft_personalizes_name_and_context():
    queue = due_followups(
        [record("ATLAS", date(2026, 12, 11), contact_name="Anah",
                context="Te mandei a amostra com 10 construtoras na sexta.",
                signals=("conversa com Anah",))],
        today=date(2026, 12, 14),
    )
    assert queue[0].decisor_class is DecisorClass.PROVAVEL_DONO
    assert "Oi, Anah" in queue[0].draft_message
    assert "amostra com 10 construtoras" in queue[0].draft_message


def test_cli_prints_queue(tmp_path):
    registry = tmp_path / "contacts.json"
    registry.write_text(json.dumps([{
        "company": "EXEMPLO", "destination": "+5548999990000",
        "first_contact_date": "2026-12-11", "whatsapp_confirmed": True,
        "signals": ["perfil correto"],
    }]), encoding="utf-8")
    result = subprocess.run(
        [sys.executable, str(REPO_ROOT / "scripts" / "prospecto_followup.py"),
         "--registry", str(registry), "--today", "2026-12-14", "--json"],
        capture_output=True, text=True, timeout=60,
    )
    assert result.returncode == 0, result.stderr
    payload = json.loads(result.stdout)
    assert payload[0]["stage"] == "D1"
    assert payload[0]["counts_toward_daily_new_limit"] is False


def test_run_seller_uses_value_first_only_with_usable_insight(tmp_path):
    from app.application.prospecting.outreach import OutreachService, SQLiteOutreachStore
    from app.application.prospecting.seller import BuyerContact, run_seller
    from tests.application.test_prospecting_seller import (
        NOW,
        StubProvider,
        authorization,
        campaign_definition,
        company,
        offer,
    )

    buyers = (company("Distribuidora Alfa", cnpj="11111111000190"),)
    contacts = {"11111111000190": BuyerContact(whatsapp="+5548999990001")}

    def run(provider, name):
        outreach = OutreachService(SQLiteOutreachStore(tmp_path / name))
        return run_seller(
            StubProvider(buyers), campaign_definition(), outreach=outreach,
            offer=offer(), authorization=authorization(), contacts=contacts,
            now=NOW, insight_provider=provider,
        )

    with_insight = run(lambda _company: insight(), "a.sqlite3")
    candidate = with_insight.candidates[0]
    assert candidate.template_id == TEMPLATE_VALOR_PRIMEIRO_V1
    assert candidate.insight_source == "receita_cnpj_duckdb competencia 2026-11"
    assert "24.622" in candidate.draft_message

    without = run(lambda _company: None, "b.sqlite3")
    candidate = without.candidates[0]
    assert candidate.template_id == TEMPLATE_APROVADO_V1
    assert candidate.insight_source is None
    assert "24.622" not in candidate.draft_message


def test_duckdb_provider_computes_from_store(tmp_path):
    duckdb = __import__("pytest").importorskip("duckdb")
    from app.adapters.infrastructure.prospecting.segment_insight_store import (
        DuckDbSegmentInsightProvider,
    )

    db = tmp_path / "store.duckdb"
    connection = duckdb.connect(str(db))
    connection.execute("CREATE TABLE municipalities (codigo VARCHAR, nome VARCHAR)")
    connection.execute(
        "CREATE TABLE establishments (uf VARCHAR, municipio VARCHAR, "
        "situacao_cadastral VARCHAR, cnae_principal VARCHAR, "
        "data_inicio_atividade VARCHAR)"
    )
    connection.executemany("INSERT INTO municipalities VALUES (?, ?)",
                           [("8105", "FLORIANOPOLIS"), ("9999", "JOINVILLE")])
    rows = [("SC", "8105", "02", "4120400", "20260601")] * 30
    rows += [("SC", "8105", "02", "4120400", "20200101")] * 10
    rows += [("SC", "8105", "08", "4120400", "20260601")] * 5  # baixadas fora
    rows += [("SC", "9999", "02", "4120400", "20260601")] * 7  # outra cidade fora
    connection.executemany("INSERT INTO establishments VALUES (?, ?, ?, ?, ?)", rows)
    connection.close()

    provider = DuckDbSegmentInsightProvider(db, competence="2026-11")
    result = provider.insight(
        segment_label="construção civil",
        region_label="na Grande Florianópolis",
        cnae_prefixes=("41", "42", "43"),
        cities=("Florianópolis",),
        recent_since=date(2026, 5, 1),
    )
    assert result is not None
    assert (result.active_total, result.opened_recent) == (40, 30)
    assert "competencia 2026-11" in result.source_ref


def test_decisor_word_boundaries_and_registry_typo_fails_loud():
    assert classify_decisor(["abandono do atendimento"]) is DecisorClass.DESCONHECIDO
    import pytest
    from pydantic import ValidationError

    with pytest.raises(ValidationError):
        ContactRecord.model_validate({
            "company": "X", "destination": "+5548999990000",
            "first_contact_date": "2026-12-11", "whatsapp_confirmed": True,
            "optout": True,
        })
