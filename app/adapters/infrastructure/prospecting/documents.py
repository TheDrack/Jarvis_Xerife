"""Ferramenta própria leve de documentos comerciais do Jarvis Prospecto.

Fatia 2 da integração CLI-Anything, redefinida pelo operador em
14/12/2026 (ADR-012): sem PC, ferramenta pesada é inviável; nada de
harness LibreOffice nem software externo pesado. Em vez disso, o Jarvis
constrói a própria ferramenta, inspirada no que existe, dentro das
regras da casa e integrada aos ambientes dele (Termux, VM, Render).

Por isso este módulo usa **somente a biblioteca padrão** do Python:

- PDF gerado à mão (objetos PDF 1.4, fontes base Helvetica, WinAnsi),
  sem reportlab/fpdf e sem binário desktop;
- XLSX gerado à mão (OOXML mínimo via ``zipfile``), sem openpyxl;
- CSV com ``csv``.

Sem rede, sem telemetria, saída determinística para a mesma entrada
(a data exibida é parâmetro, nunca relógio escondido). Nenhum dado
real de lead vive neste código: leads entram por parâmetro e os
arquivos gerados ficam fora do repositório (dados no Supabase/Termux).
"""

from __future__ import annotations

import csv
import io
import re
import zipfile
from dataclasses import dataclass, field
from typing import Any, Iterable, Mapping, Sequence
from xml.sax.saxutils import escape as _xml_escape

MAX_LEADS = 50
_MAX_FIELD_CHARS = 200

# Identidade visual Jarvis Prospecto (azul profundo + ciano).
_NAVY = (0.05, 0.13, 0.29)
_CYAN = (0.05, 0.65, 0.85)
_INK = (0.12, 0.14, 0.18)
_MUTED = (0.42, 0.46, 0.52)
_ZEBRA = (0.94, 0.96, 0.98)
_WHITE = (1.0, 1.0, 1.0)

_SOURCE_NOTE = (
    "Fonte: Receita Federal - Dados Abertos do CNPJ. "
    "Contatos conferidos na data de geração; validade do dado garantida, "
    "resposta da empresa não é prometida."
)


def _clean(value: Any, *, field_name: str) -> str:
    if value is None:
        return ""
    if not isinstance(value, str):
        value = str(value)
    # Remove controles (inclusive quebra de linha) de dado externo:
    # documento comercial nunca carrega comando embutido em campo.
    value = re.sub(r"[\x00-\x1f\x7f]", " ", value).strip()
    value = re.sub(r"\s+", " ", value)
    if len(value) > _MAX_FIELD_CHARS:
        raise ValueError(f"{field_name} excede {_MAX_FIELD_CHARS} caracteres")
    return value


@dataclass(frozen=True)
class Lead:
    """Uma empresa da amostra. Campos de contato podem faltar."""

    name: str
    cnpj: str = ""
    phone: str = ""
    email: str = ""
    city: str = ""
    segment: str = ""

    @classmethod
    def from_mapping(cls, raw: Mapping[str, Any]) -> "Lead":
        aliases = {
            "name": ("name", "nome", "empresa", "razao_social"),
            "cnpj": ("cnpj",),
            "phone": ("phone", "telefone", "whatsapp"),
            "email": ("email", "e-mail", "e_mail"),
            "city": ("city", "cidade", "municipio"),
            "segment": ("segment", "segmento", "setor"),
        }
        values: dict[str, str] = {}
        for field_name, keys in aliases.items():
            found = ""
            for key in keys:
                if raw.get(key):
                    found = _clean(raw[key], field_name=field_name)
                    break
            values[field_name] = found
        if not values["name"]:
            raise ValueError("lead sem nome/empresa")
        return cls(**values)


def normalize_leads(raw_leads: Iterable[Mapping[str, Any] | Lead]) -> list[Lead]:
    leads = [
        item if isinstance(item, Lead) else Lead.from_mapping(item)
        for item in raw_leads
    ]
    if not leads:
        raise ValueError("amostra vazia: nenhum lead")
    if len(leads) > MAX_LEADS:
        raise ValueError(f"amostra excede {MAX_LEADS} leads")
    return leads


@dataclass(frozen=True)
class OfferPricing:
    """Preços da oferta em um lugar só; sobrescrevível por parâmetro."""

    essential_per_lead: float = 0.50
    professional_per_lead: float = 1.50
    launch_leads: int = 116
    launch_price: float = 99.00
    premium_campaign: float = 497.00

    def __post_init__(self) -> None:
        for name in (
            "essential_per_lead",
            "professional_per_lead",
            "launch_price",
            "premium_campaign",
        ):
            value = getattr(self, name)
            if isinstance(value, bool) or not isinstance(value, (int, float)):
                raise ValueError(f"{name} deve ser numero")
            if not 0 < value <= 1_000_000:
                raise ValueError(f"{name} fora da faixa aceita")
        if (
            isinstance(self.launch_leads, bool)
            or not isinstance(self.launch_leads, int)
            or not 1 <= self.launch_leads <= 100_000
        ):
            raise ValueError("launch_leads fora da faixa aceita")

    @classmethod
    def from_mapping(cls, raw: Mapping[str, Any] | None) -> "OfferPricing":
        if not raw:
            return cls()
        allowed = {
            "essential_per_lead",
            "professional_per_lead",
            "launch_leads",
            "launch_price",
            "premium_campaign",
        }
        unknown = sorted(set(raw) - allowed)
        if unknown:
            raise ValueError(f"precos desconhecidos: {', '.join(unknown)}")
        return cls(**{key: raw[key] for key in raw})


def format_brl(value: float) -> str:
    text = f"{value:,.2f}"  # 1,234.56
    text = text.replace(",", "X").replace(".", ",").replace("X", ".")
    return f"R$ {text}"


# ---------------------------------------------------------------------------
# PDF mínimo (stdlib): páginas com texto, retângulos e linhas.
# ---------------------------------------------------------------------------


def _pdf_text(value: str) -> bytes:
    raw = value.encode("cp1252", errors="replace")
    return (
        raw.replace(b"\\", b"\\\\")
        .replace(b"(", b"\\(")
        .replace(b")", b"\\)")
        .replace(b"\r", b" ")
        .replace(b"\n", b" ")
    )


def _fit(text: str, max_width: float, size: float) -> str:
    """Trunca com reticências usando largura média da Helvetica."""
    char_width = size * 0.52
    max_chars = max(1, int(max_width / char_width))
    if len(text) <= max_chars:
        return text
    return text[: max(1, max_chars - 1)].rstrip() + "…"


class _Page:
    def __init__(self, width: float, height: float) -> None:
        self.width = width
        self.height = height
        self._ops: list[bytes] = []

    def rect(self, x, y, w, h, color) -> None:
        r, g, b = color
        self._ops.append(
            f"{r:.3f} {g:.3f} {b:.3f} rg {x:.1f} {y:.1f} {w:.1f} {h:.1f} re f".encode()
        )

    def line(self, x1, y1, x2, y2, color, width=0.7) -> None:
        r, g, b = color
        self._ops.append(
            f"{r:.3f} {g:.3f} {b:.3f} RG {width:.1f} w "
            f"{x1:.1f} {y1:.1f} m {x2:.1f} {y2:.1f} l S".encode()
        )

    def text(self, x, y, value, *, size=10, bold=False, color=_INK) -> None:
        font = "F2" if bold else "F1"
        r, g, b = color
        self._ops.append(
            b"BT /" + font.encode() + f" {size:.1f} Tf {r:.3f} {g:.3f} {b:.3f} rg "
            f"{x:.1f} {y:.1f} Td (".encode()
            + _pdf_text(value)
            + b") Tj ET"
        )

    def content(self) -> bytes:
        return b"\n".join(self._ops)


def _build_pdf(pages: Sequence[_Page], title: str) -> bytes:
    """Monta PDF 1.4 determinístico (sem relógio, sem ID aleatório)."""
    objects: list[bytes] = []

    def add(body: bytes) -> int:
        objects.append(body)
        return len(objects)  # número do objeto (1-based)

    font_regular = add(
        b"<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica "
        b"/Encoding /WinAnsiEncoding >>"
    )
    font_bold = add(
        b"<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica-Bold "
        b"/Encoding /WinAnsiEncoding >>"
    )
    page_ids: list[int] = []
    content_ids: list[int] = []
    for page in pages:
        stream = page.content()
        content_ids.append(
            add(
                b"<< /Length " + str(len(stream)).encode() + b" >>\nstream\n"
                + stream + b"\nendstream"
            )
        )
    pages_id_placeholder = len(objects) + len(pages) + 1
    for page, content_id in zip(pages, content_ids):
        page_ids.append(
            add(
                f"<< /Type /Page /Parent {pages_id_placeholder} 0 R "
                f"/MediaBox [0 0 {page.width:.0f} {page.height:.0f}] "
                f"/Resources << /Font << /F1 {font_regular} 0 R "
                f"/F2 {font_bold} 0 R >> >> /Contents {content_id} 0 R >>".encode()
            )
        )
    kids = " ".join(f"{pid} 0 R" for pid in page_ids)
    pages_id = add(f"<< /Type /Pages /Kids [{kids}] /Count {len(pages)} >>".encode())
    assert pages_id == pages_id_placeholder
    info_id = add(
        b"<< /Title (" + _pdf_text(title) + b") /Producer (Jarvis Prospecto) >>"
    )
    catalog_id = add(f"<< /Type /Catalog /Pages {pages_id} 0 R >>".encode())

    out = bytearray(b"%PDF-1.4\n%\xe2\xe3\xcf\xd3\n")
    offsets: list[int] = []
    for index, body in enumerate(objects, start=1):
        offsets.append(len(out))
        out += f"{index} 0 obj\n".encode() + body + b"\nendobj\n"
    xref = len(out)
    out += f"xref\n0 {len(objects) + 1}\n".encode()
    out += b"0000000000 65535 f \n"
    for offset in offsets:
        out += f"{offset:010d} 00000 n \n".encode()
    out += (
        f"trailer\n<< /Size {len(objects) + 1} /Root {catalog_id} 0 R "
        f"/Info {info_id} 0 R >>\nstartxref\n{xref}\n%%EOF\n"
    ).encode()
    return bytes(out)


def _wrap(text: str, max_width: float, size: float) -> list[str]:
    char_width = size * 0.52
    max_chars = max(10, int(max_width / char_width))
    lines: list[str] = []
    current = ""
    for word in text.split():
        candidate = f"{current} {word}".strip()
        if len(candidate) <= max_chars:
            current = candidate
        else:
            if current:
                lines.append(current)
            current = word
    if current:
        lines.append(current)
    return lines or [""]


def _header(page: _Page, title: str, subtitle: str) -> None:
    page.rect(0, page.height - 74, page.width, 74, _NAVY)
    page.rect(0, page.height - 78, page.width, 4, _CYAN)
    page.text(36, page.height - 42, "JARVIS PROSPECTO", size=11, bold=True, color=_CYAN)
    page.text(36, page.height - 64, title, size=17, bold=True, color=_WHITE)
    if subtitle:
        page.text(
            page.width - 36 - len(subtitle) * 5.2,
            page.height - 64,
            subtitle,
            size=10,
            color=_WHITE,
        )


def _footer(page: _Page, generated_on: str, page_number: int, total: int) -> None:
    page.line(36, 44, page.width - 36, 44, _CYAN, width=1.0)
    note_lines = _wrap(_SOURCE_NOTE, page.width - 230, 7.5)[:2]
    for offset, line in enumerate(note_lines):
        page.text(36, 34 - offset * 9, line, size=7.5, color=_MUTED)
    right = f"Gerado em {generated_on}  |  {page_number}/{total}"
    page.text(page.width - 36 - len(right) * 4.0, 32, right, size=7.5, color=_MUTED)


def render_sample_pdf(
    leads: Iterable[Mapping[str, Any] | Lead],
    *,
    segment: str = "",
    city: str = "",
    generated_on: str,
) -> bytes:
    """PDF paisagem da amostra (nome, CNPJ, telefone, e-mail, cidade)."""
    rows = normalize_leads(leads)
    segment = _clean(segment, field_name="segment")
    city = _clean(city, field_name="city")
    generated_on = _clean(generated_on, field_name="generated_on")
    if not generated_on:
        raise ValueError("generated_on é obrigatório (determinismo)")

    width, height = 842.0, 595.0  # A4 paisagem
    columns = [
        ("Empresa", 250),
        ("CNPJ", 130),
        ("Telefone", 125),
        ("E-mail", 185),
        ("Cidade", 80),
    ]
    subtitle = " - ".join(part for part in (segment, city) if part)
    per_page = 12
    chunks = [rows[i : i + per_page] for i in range(0, len(rows), per_page)]
    pages: list[_Page] = []
    for index, chunk in enumerate(chunks):
        page = _Page(width, height)
        _header(page, f"Amostra de empresas ({len(rows)})", subtitle)
        y = height - 140
        page.text(
            36,
            y + 34,
            "Empresas ativas da região, com CNPJ, telefone e e-mail conferidos.",
            size=10,
            color=_MUTED,
        )
        x = 36.0
        page.rect(36, y - 6, width - 72, 24, _NAVY)
        for label, col_width in columns:
            page.text(x + 8, y + 2, label, size=10, bold=True, color=_WHITE)
            x += col_width
        y -= 6
        for row_index, lead in enumerate(chunk):
            y -= 30
            if row_index % 2 == 0:
                page.rect(36, y - 8, width - 72, 30, _ZEBRA)
            values = [lead.name, lead.cnpj, lead.phone, lead.email, lead.city]
            x = 36.0
            for (label, col_width), value in zip(columns, values):
                page.text(
                    x + 8,
                    y + 2,
                    _fit(value or "-", col_width - 14, 9.5),
                    size=9.5,
                    bold=(label == "Empresa"),
                )
                x += col_width
        _footer(page, generated_on, index + 1, len(chunks))
        pages.append(page)
    return _build_pdf(pages, "Jarvis Prospecto - Amostra de empresas")


def render_offer_pdf(
    *,
    client_name: str = "",
    segment: str = "",
    city: str = "",
    generated_on: str,
    pricing: OfferPricing | Mapping[str, Any] | None = None,
    validity_days: int = 7,
) -> bytes:
    """PDF retrato da proposta com os três níveis, preço por parâmetro."""
    prices = (
        pricing
        if isinstance(pricing, OfferPricing)
        else OfferPricing.from_mapping(pricing)
    )
    client_name = _clean(client_name, field_name="client_name")
    segment = _clean(segment, field_name="segment") or "empresas"
    city = _clean(city, field_name="city")
    generated_on = _clean(generated_on, field_name="generated_on")
    if not generated_on:
        raise ValueError("generated_on é obrigatório (determinismo)")
    if (
        isinstance(validity_days, bool)
        or not isinstance(validity_days, int)
        or not 1 <= validity_days <= 90
    ):
        raise ValueError("validity_days fora da faixa aceita")

    width, height = 595.0, 842.0  # A4 retrato
    page = _Page(width, height)
    _header(page, "Proposta Jarvis Prospecto", city)
    y = height - 130
    greeting = f"Olá{', ' + client_name if client_name else ''}!"
    page.text(36, y, greeting, size=12, bold=True)
    y -= 24
    intro = (
        f"Lista de {segment} ativas"
        + (f" em {city} e região" if city else " da região")
        + ", com CNPJ, telefone e e-mail conferidos na base oficial."
    )
    for line in _wrap(intro, width - 72, 11):
        page.text(36, y, line, size=11, color=_INK)
        y -= 18
    y -= 2
    page.text(
        36,
        y,
        "Você prospecta direto, sem depender de indicação ou busca manual.",
        size=11,
        color=_MUTED,
    )

    tiers = [
        (
            "Essencial",
            f"{format_brl(prices.essential_per_lead)} por lead",
            "Lista do segmento com CNPJ, telefone e e-mail.",
        ),
        (
            "Profissional",
            f"{format_brl(prices.professional_per_lead)} por lead",
            f"Lançamento: {prices.launch_leads} leads por "
            f"{format_brl(prices.launch_price)}. Segmento e região à escolha, "
            "contatos conferidos.",
        ),
        (
            "Premium",
            f"{format_brl(prices.premium_campaign)} por campanha",
            "Campanha completa de prospecção sobre a lista entregue.",
        ),
    ]
    y -= 36
    for name, price, description in tiers:
        page.rect(36, y - 58, width - 72, 72, _ZEBRA)
        page.rect(36, y - 58, 5, 72, _CYAN)
        page.text(54, y - 2, name, size=13, bold=True, color=_NAVY)
        page.text(
            width - 54 - len(price) * 7.3, y - 2, price, size=13, bold=True
        )
        for offset, line in enumerate(_wrap(description, width - 108, 10.5)[:2]):
            page.text(54, y - 26 - offset * 15, line, size=10.5)
        y -= 88

    y -= 6
    page.text(36, y, "Como funciona", size=12, bold=True, color=_NAVY)
    steps = [
        "1. Você escolhe segmento e região.",
        "2. Recebe a amostra e confere se os contatos funcionam.",
        "3. Aprovando, recebe a lista completa e paga via Pix.",
    ]
    for step in steps:
        y -= 20
        page.text(36, y, step, size=11)
    y -= 32
    for line in _wrap(
        "Garantia: validade do dado. Se um contato estiver inválido, "
        "ele é reposto. Resposta da empresa não é prometida.",
        width - 72,
        10,
    ):
        page.text(36, y, line, size=10, color=_MUTED)
        y -= 16
    y -= 4
    page.text(
        36,
        y,
        f"Proposta válida por {validity_days} dias a partir de {generated_on}.",
        size=10,
        color=_MUTED,
    )
    _footer(page, generated_on, 1, 1)
    return _build_pdf([page], "Jarvis Prospecto - Proposta")


# ---------------------------------------------------------------------------
# Planilha XLSX mínima (OOXML via zipfile) e CSV.
# ---------------------------------------------------------------------------

_HEADERS = ["Empresa", "CNPJ", "Telefone", "E-mail", "Cidade", "Segmento"]


def _lead_row(lead: Lead) -> list[str]:
    return [lead.name, lead.cnpj, lead.phone, lead.email, lead.city, lead.segment]


def render_sample_csv(leads: Iterable[Mapping[str, Any] | Lead]) -> bytes:
    rows = normalize_leads(leads)
    buffer = io.StringIO(newline="")
    writer = csv.writer(buffer, delimiter=";", quoting=csv.QUOTE_MINIMAL)
    writer.writerow(_HEADERS)
    for lead in rows:
        # Anti formula-injection: celula comecando com = + - @ vira texto.
        writer.writerow(
            [
                "'" + value if value[:1] in ("=", "+", "-", "@") else value
                for value in _lead_row(lead)
            ]
        )
    return buffer.getvalue().encode("utf-8-sig")


def _column_letter(index: int) -> str:
    letters = ""
    index += 1
    while index:
        index, remainder = divmod(index - 1, 26)
        letters = chr(65 + remainder) + letters
    return letters


def render_sample_xlsx(leads: Iterable[Mapping[str, Any] | Lead]) -> bytes:
    """XLSX leve sem openpyxl: uma aba, cabeçalho em negrito, larguras."""
    rows = normalize_leads(leads)
    widths = [42, 20, 18, 34, 20, 24]
    cols = "".join(
        f'<col min="{i + 1}" max="{i + 1}" width="{w}" customWidth="1"/>'
        for i, w in enumerate(widths)
    )
    sheet_rows: list[str] = []
    all_rows = [_HEADERS] + [_lead_row(lead) for lead in rows]
    for row_index, values in enumerate(all_rows, start=1):
        cells = []
        for col_index, value in enumerate(values):
            ref = f"{_column_letter(col_index)}{row_index}"
            style = ' s="1"' if row_index == 1 else ""
            cells.append(
                f'<c r="{ref}" t="inlineStr"{style}>'
                f"<is><t>{_xml_escape(value)}</t></is></c>"
            )
        sheet_rows.append(f'<row r="{row_index}">{"".join(cells)}</row>')
    sheet = (
        '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
        '<worksheet xmlns="http://schemas.openxmlformats.org/'
        'spreadsheetml/2006/main">'
        f"<cols>{cols}</cols>"
        '<sheetViews><sheetView workbookViewId="0">'
        '<pane ySplit="1" topLeftCell="A2" activePane="bottomLeft" '
        'state="frozen"/></sheetView></sheetViews>'
        f"<sheetData>{''.join(sheet_rows)}</sheetData></worksheet>"
    )
    workbook = (
        '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
        '<workbook xmlns="http://schemas.openxmlformats.org/'
        'spreadsheetml/2006/main" '
        'xmlns:r="http://schemas.openxmlformats.org/officeDocument/'
        '2006/relationships"><sheets>'
        '<sheet name="Amostra" sheetId="1" r:id="rId1"/></sheets></workbook>'
    )
    workbook_rels = (
        '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
        '<Relationships xmlns="http://schemas.openxmlformats.org/'
        'package/2006/relationships">'
        '<Relationship Id="rId1" Type="http://schemas.openxmlformats.org/'
        'officeDocument/2006/relationships/worksheet" '
        'Target="worksheets/sheet1.xml"/>'
        '<Relationship Id="rId2" Type="http://schemas.openxmlformats.org/'
        'officeDocument/2006/relationships/styles" '
        'Target="styles.xml"/></Relationships>'
    )
    styles = (
        '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
        '<styleSheet xmlns="http://schemas.openxmlformats.org/'
        'spreadsheetml/2006/main">'
        '<fonts count="2"><font><sz val="11"/><name val="Calibri"/></font>'
        '<font><b/><sz val="11"/><name val="Calibri"/></font></fonts>'
        '<fills count="2"><fill><patternFill patternType="none"/></fill>'
        '<fill><patternFill patternType="gray125"/></fill></fills>'
        '<borders count="1"><border/></borders>'
        '<cellXfs count="2"><xf numFmtId="0" fontId="0"/>'
        '<xf numFmtId="0" fontId="1" applyFont="1"/></cellXfs></styleSheet>'
    )
    content_types = (
        '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
        '<Types xmlns="http://schemas.openxmlformats.org/package/2006/'
        'content-types">'
        '<Default Extension="rels" ContentType="application/vnd.'
        'openxmlformats-package.relationships+xml"/>'
        '<Default Extension="xml" ContentType="application/xml"/>'
        '<Override PartName="/xl/workbook.xml" ContentType="application/'
        'vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/>'
        '<Override PartName="/xl/worksheets/sheet1.xml" ContentType='
        '"application/vnd.openxmlformats-officedocument.spreadsheetml.'
        'worksheet+xml"/>'
        '<Override PartName="/xl/styles.xml" ContentType="application/vnd.'
        'openxmlformats-officedocument.spreadsheetml.styles+xml"/></Types>'
    )
    root_rels = (
        '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
        '<Relationships xmlns="http://schemas.openxmlformats.org/'
        'package/2006/relationships">'
        '<Relationship Id="rId1" Type="http://schemas.openxmlformats.org/'
        'officeDocument/2006/relationships/officeDocument" '
        'Target="xl/workbook.xml"/></Relationships>'
    )
    parts = [
        ("[Content_Types].xml", content_types),
        ("_rels/.rels", root_rels),
        ("xl/workbook.xml", workbook),
        ("xl/_rels/workbook.xml.rels", workbook_rels),
        ("xl/styles.xml", styles),
        ("xl/worksheets/sheet1.xml", sheet),
    ]
    buffer = io.BytesIO()
    with zipfile.ZipFile(buffer, "w", zipfile.ZIP_DEFLATED) as archive:
        for name, content in parts:
            info = zipfile.ZipInfo(name, date_time=(1980, 1, 1, 0, 0, 0))
            info.compress_type = zipfile.ZIP_DEFLATED
            archive.writestr(info, content.encode("utf-8"))
    return buffer.getvalue()


__all__ = [
    "MAX_LEADS",
    "Lead",
    "OfferPricing",
    "format_brl",
    "normalize_leads",
    "render_offer_pdf",
    "render_sample_csv",
    "render_sample_pdf",
    "render_sample_xlsx",
]
