"""Testes da ferramenta própria de documentos do Prospecto (ADR-012 fatia 2).

Só dados falsos. Prova: PDF/XLSX/CSV determinísticos gerados com
stdlib, preços parametrizados, adapter confinado ao diretório de
saída e gateway fail-closed (sem grant nega e nada é escrito).
"""

from __future__ import annotations

import io
import zipfile
from datetime import datetime, timedelta, timezone
from pathlib import Path

import pytest

from app.adapters.infrastructure.prospecting.document_adapter import (
    ProspectingDocumentsAdapter,
)
from app.adapters.infrastructure.prospecting.documents import (
    OfferPricing,
    format_brl,
    render_offer_pdf,
    render_sample_csv,
    render_sample_pdf,
    render_sample_xlsx,
)
from app.domain.tools.registry import ToolRegistry
from app.multiagent.tool_gateway import ToolGateway, ToolPolicy
from app.runtime.toolbox import (
    ToolAuthorizationDecision,
    ToolDispatcher,
)

FAKE_LEADS = [
    {
        "name": f"Empresa Falsa {i:02d} LTDA",
        "cnpj": f"00.000.00{i}/0001-00",
        "phone": f"(48) 90000-000{i}",
        "email": f"contato{i}@exemplo.invalid",
        "city": "Florianópolis",
        "segment": "construtoras",
    }
    for i in range(1, 11)
]


def test_sample_pdf_is_valid_and_deterministic():
    first = render_sample_pdf(
        FAKE_LEADS, segment="construtoras", city="Florianópolis",
        generated_on="14/12/2026",
    )
    second = render_sample_pdf(
        FAKE_LEADS, segment="construtoras", city="Florianópolis",
        generated_on="14/12/2026",
    )
    assert first == second
    assert first.startswith(b"%PDF-1.4")
    assert first.rstrip().endswith(b"%%EOF")
    assert b"Empresa Falsa 01" in first
    assert b"Receita Federal" in first
    assert b"14/12/2026" in first


def test_sample_pdf_escapes_hostile_field_text():
    leads = [{"name": "X) Tj ET evil (", "email": "a@b.invalid"}]
    content = render_sample_pdf(leads, generated_on="14/12/2026")
    assert b"X\\) Tj ET evil \\(" in content
    assert b"(X) Tj" not in content


def test_sample_pdf_rejects_empty_and_oversized():
    with pytest.raises(ValueError, match="vazia"):
        render_sample_pdf([], generated_on="14/12/2026")
    with pytest.raises(ValueError, match="excede"):
        render_sample_pdf(FAKE_LEADS * 6, generated_on="14/12/2026")
    with pytest.raises(ValueError, match="obrigatório"):
        render_sample_pdf(FAKE_LEADS, generated_on="")


def test_offer_pdf_prices_come_from_parameters():
    default = render_offer_pdf(generated_on="14/12/2026")
    assert "R$ 0,50".encode("cp1252") in default
    assert "R$ 99,00".encode("cp1252") in default
    assert "R$ 497,00".encode("cp1252") in default
    custom = render_offer_pdf(
        generated_on="14/12/2026",
        pricing={"launch_price": 149.0, "launch_leads": 200},
    )
    assert "R$ 149,00".encode("cp1252") in custom
    assert b"200 leads" in custom
    assert format_brl(1234.5) == "R$ 1.234,50"
    with pytest.raises(ValueError, match="desconhecidos"):
        OfferPricing.from_mapping({"desconto": 10})


def test_sample_xlsx_is_real_ooxml_and_deterministic():
    first = render_sample_xlsx(FAKE_LEADS)
    assert first == render_sample_xlsx(FAKE_LEADS)
    with zipfile.ZipFile(io.BytesIO(first)) as archive:
        assert archive.testzip() is None
        sheet = archive.read("xl/worksheets/sheet1.xml").decode()
    assert "Empresa Falsa 01" in sheet
    assert "contato1@exemplo.invalid" in sheet


def test_sample_xlsx_escapes_xml():
    content = render_sample_xlsx([{"name": "<script>&"}])
    with zipfile.ZipFile(io.BytesIO(content)) as archive:
        sheet = archive.read("xl/worksheets/sheet1.xml").decode()
    assert "<script>" not in sheet
    assert "&lt;script&gt;&amp;" in sheet


def test_sample_csv_br_excel_friendly():
    content = render_sample_csv(FAKE_LEADS)
    assert content.startswith(b"\xef\xbb\xbf")  # BOM p/ Excel
    text = content.decode("utf-8-sig")
    assert text.splitlines()[0] == "Empresa;CNPJ;Telefone;E-mail;Cidade;Segmento"
    assert "Empresa Falsa 01" in text


def test_sample_csv_neutralizes_formula_injection():
    content = render_sample_csv([{"name": "=cmd|' /C calc'!A0"}])
    assert "'=cmd" in content.decode("utf-8-sig")


def test_adapter_writes_only_inside_output_dir(tmp_path: Path):
    adapter = ProspectingDocumentsAdapter(output_dir=tmp_path)
    result = adapter.generate_sample_pdf(
        leads=FAKE_LEADS, generated_on="14/12/2026", slug="amostra-teste"
    )
    assert result["success"] is True
    assert Path(result["path"]).parent == tmp_path.resolve()
    assert Path(result["path"]).read_bytes().startswith(b"%PDF")
    with pytest.raises(ValueError, match="slug"):
        adapter.generate_sample_pdf(
            leads=FAKE_LEADS, generated_on="14/12/2026", slug="../escape"
        )
    with pytest.raises(ValueError, match="format"):
        adapter.generate_sample_spreadsheet(leads=FAKE_LEADS, format="exe")


class _Authorizer:
    def authorize_tool(self, request, manifest):
        return ToolAuthorizationDecision(
            granted=True,
            principal_id="test-principal",
            session_id="test-session",
            tool_id=manifest.tool_id,
            tool_version=manifest.version,
            capability=request.capability or manifest.capabilities[0],
            scope=request.scope,
            operation=manifest.operation,
            approval_id=request.approval_id,
            correlation_id=request.correlation_id,
            expires_at=datetime.now(timezone.utc) + timedelta(minutes=1),
        )


def _dispatcher(tmp_path: Path, gateway, events: list) -> ToolDispatcher:
    adapter = ProspectingDocumentsAdapter(output_dir=tmp_path)
    return ToolDispatcher(
        ToolRegistry.from_file(),
        resolver=lambda adapter_id: (
            adapter if adapter_id == "prospecting_documents_adapter" else None
        ),
        authorizer=_Authorizer(),
        event_sink=events.append,
        gateway=gateway,
    )


def _dispatch(dispatcher: ToolDispatcher):
    return dispatcher.dispatch(
        {
            "tool_id": "prospecting.documents.sample_pdf",
            "arguments": {
                "leads": FAKE_LEADS,
                "generated_on": "14/12/2026",
                "slug": "amostra-gateway",
            },
            "idempotency_key": "test-doc-1",
            "approval_id": "test-approval-1",
        }
    )


def test_dispatch_without_grant_denied_and_writes_nothing(tmp_path: Path):
    events: list = []
    gateway = ToolGateway(ToolPolicy.from_granted_tools([]))
    result = _dispatch(_dispatcher(tmp_path, gateway, events))
    assert result.success is False
    assert result.error_code == "gateway_denied"
    assert list(tmp_path.iterdir()) == []
    assert events and events[-1].status != "succeeded"


def test_dispatch_with_grant_generates_and_audits(tmp_path: Path):
    events: list = []
    gateway = ToolGateway(
        ToolPolicy.from_granted_tools(["prospecting.documents.sample_pdf"])
    )
    result = _dispatch(_dispatcher(tmp_path, gateway, events))
    assert result.success is True
    assert Path(result.output["path"]).is_file()
    assert result.output["leads"] == 10
    assert events and events[-1].status == "succeeded"
