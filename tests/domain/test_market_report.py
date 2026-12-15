"""Relatório de mercado local: agregação só das linhas recebidas,
PDF com marca de exemplo e oferta genérica de serviço. Dados falsos."""
from __future__ import annotations

import pytest

from app.adapters.infrastructure.prospecting.documents import (
    render_market_report_pdf,
    render_service_offer_pdf,
)
from app.domain.self_funding import build_market_report

FAKE_ROWS = [
    {"cidade": "Florianópolis", "porte": "ME", "ano_abertura": "2024",
     "telefone": "48 90000-0001", "email": "a@exemplo.invalid",
     "whatsapp_candidate": True},
    {"cidade": "Florianópolis", "porte": "MEI", "data_inicio_atividade": "2023-05-01",
     "telefone": "48 3000-0002"},
    {"cidade": "São José", "porte": "ME", "data_inicio_atividade": "01/02/2024",
     "email": "b@exemplo.invalid"},
    {"cidade": "São José"},  # sem porte/ano/contato: conta no total, fora das quebras
]


def test_aggregation_counts_only_received_rows():
    report = build_market_report(
        FAKE_ROWS, segment="construtoras", city="Grande Florianópolis",
        competence="2026-11", example=True,
    )
    assert report.total == 4
    assert report.by_city == (("Florianópolis", 2), ("São José", 2))
    assert dict(report.by_size) == {"ME": 2, "MEI": 1}
    assert report.opened_by_year == (("2023", 1), ("2024", 2))
    assert report.with_phone == 2
    assert report.with_email == 2
    assert report.with_whatsapp_candidate == 1
    assert report.percent(2) == 50.0
    assert report.as_dict()["example"] is True


def test_aggregation_rejects_empty_and_bad_rows():
    with pytest.raises(ValueError):
        build_market_report([], segment="x")
    with pytest.raises(ValueError):
        build_market_report([{"cidade": "Y"}], segment="")
    with pytest.raises(ValueError):
        build_market_report(["nao-e-dict"], segment="x")  # type: ignore[list-item]


def test_market_report_pdf_example_marked_and_deterministic():
    report = build_market_report(FAKE_ROWS, segment="construtoras",
                                 example=True, competence="2026-11")
    pdf = render_market_report_pdf(report.as_dict(), generated_on="14/12/2026",
                                   price_brl=147.0)
    assert pdf.startswith(b"%PDF-1.4")
    assert "DADOS DE EXEMPLO".encode("cp1252") in pdf
    again = render_market_report_pdf(report.as_dict(), generated_on="14/12/2026",
                                     price_brl=147.0)
    assert pdf == again


def test_market_report_pdf_without_example_has_no_banner():
    report = build_market_report(FAKE_ROWS, segment="construtoras",
                                 competence="2026-11")
    pdf = render_market_report_pdf(report.as_dict(), generated_on="14/12/2026")
    assert b"DADOS DE EXEMPLO" not in pdf


def test_market_report_pdf_rejects_invented_or_bad_counts():
    with pytest.raises(ValueError):
        render_market_report_pdf({"segment": "x", "total": 0},
                                 generated_on="14/12/2026")
    with pytest.raises(ValueError):
        render_market_report_pdf({"segment": "x", "total": -3},
                                 generated_on="14/12/2026")
    with pytest.raises(ValueError):
        render_market_report_pdf(
            {"segment": "x", "total": 3, "by_city": [["Y", "muitos"]]},
            generated_on="14/12/2026",
        )


def test_service_offer_pdf_renders_prices_and_terms():
    pdf = render_service_offer_pdf(
        title="Atendente de WhatsApp com IA",
        subtitle="Empresa local",
        intro="Atendimento automático no seu número oficial.",
        bullets=["Responde dúvidas frequentes", "Encaminha para humano"],
        price_lines=[["Instalação", "R$ 497", "Configuração completa"],
                     ["Mensalidade", "R$ 147/mês"]],
        terms=["Conta e número do cliente", "Sem disparo em massa"],
        generated_on="14/12/2026",
    )
    assert pdf.startswith(b"%PDF-1.4")
    assert "R$ 497".encode("cp1252") in pdf
    with pytest.raises(ValueError):
        render_service_offer_pdf(title="", generated_on="14/12/2026")
    with pytest.raises(ValueError):
        render_service_offer_pdf(title="X", generated_on="14/12/2026",
                                 price_lines=[["só-um"]])


def test_renderers_reject_inconsistent_counts_and_string_lists():
    with pytest.raises(ValueError):
        render_market_report_pdf(
            {"segment": "x", "total": 3, "with_phone": 9},
            generated_on="14/12/2026",
        )
    with pytest.raises(ValueError):
        render_service_offer_pdf(title="X", generated_on="14/12/2026",
                                 bullets="não é lista")
