"""Value-first first contact: a real, sourced number before asking anything.

The approved template (``seller.draft_first_message``, preserved unchanged)
asks for trust before giving value: it offers a sample and asks permission.
This module adds a second template, ``valor_primeiro_v1``, that opens with a
concrete aggregate computed from the structured registry base (Receita
Federal CNPJ open data, materialized in DuckDB) — e.g. how many companies
of the recipient's segment are active in the region and how many opened in
recent months — and only then offers the sample.

Honesty rules, enforced by construction:

- Numbers are never invented here. They arrive in a ``SegmentInsight``
  computed by a provider from a structured source (DuckDB store or an
  aggregates CSV produced from it), carrying ``source_ref`` provenance.
- Without an insight (no provider, no data, zero/implausible counts) the
  draft falls back to the approved template verbatim — no number, no
  placeholder, no rounding-up of a weak signal.
- The insight is an aggregate over public registry data; it contains no
  personal data and names no third-party company.
"""

from __future__ import annotations

import csv
import unicodedata
from datetime import date
from pathlib import Path
from typing import Iterable, Mapping, Optional

from pydantic import BaseModel, ConfigDict, Field

TEMPLATE_APROVADO_V1 = "aprovado_v1"
TEMPLATE_VALOR_PRIMEIRO_V1 = "valor_primeiro_v1"

# Minimum counts for the number to be worth stating. Below this the signal
# is weak and the honest move is the plain approved template.
_MIN_ACTIVE_TOTAL = 20
_MIN_OPENED_RECENT = 5


class SegmentInsight(BaseModel):
    """Aggregate registry fact about a segment in a region, with provenance."""

    model_config = ConfigDict(frozen=True, extra="forbid", str_strip_whitespace=True)

    segment_label: str = Field(min_length=2, max_length=120)
    region_label: str = Field(min_length=2, max_length=120)
    active_total: int = Field(ge=0)
    opened_recent: int = Field(ge=0)
    recent_since: date
    # Provenance, e.g. "receita_cnpj_duckdb competencia 2026-11".
    source_ref: str = Field(min_length=3, max_length=200)

    @property
    def is_usable(self) -> bool:
        return (
            self.active_total >= _MIN_ACTIVE_TOTAL
            and self.opened_recent >= _MIN_OPENED_RECENT
            and self.opened_recent <= self.active_total
        )


def _normalize(value: str) -> str:
    decomposed = unicodedata.normalize("NFKD", value or "")
    return "".join(ch for ch in decomposed if not unicodedata.combining(ch)).casefold().strip()


def insight_from_rows(
    rows: Iterable[Mapping[str, object]],
    *,
    segment_label: str,
    region_label: str,
    cnae_prefixes: Iterable[str],
    cities: Iterable[str],
    recent_since: date,
    source_ref: str,
) -> Optional[SegmentInsight]:
    """Compute an insight from structured registry rows (pure, testable).

    Each row needs ``cnae_principal``, ``city``, ``situacao_cadastral``
    (``"02"`` = ativa) and ``data_inicio_atividade`` (``YYYYMMDD``). Rows
    missing any of these are ignored rather than guessed.
    """
    prefixes = tuple(p.strip() for p in cnae_prefixes if p and p.strip())
    wanted_cities = {_normalize(c) for c in cities if c and c.strip()}
    if not prefixes or not wanted_cities:
        return None
    since = recent_since.strftime("%Y%m%d")
    active = 0
    opened_recent = 0
    for row in rows:
        if str(row.get("situacao_cadastral") or "").strip() != "02":
            continue
        cnae = str(row.get("cnae_principal") or "").strip()
        if not any(cnae.startswith(prefix) for prefix in prefixes):
            continue
        if _normalize(str(row.get("city") or "")) not in wanted_cities:
            continue
        active += 1
        opened = str(row.get("data_inicio_atividade") or "").strip()
        if len(opened) == 8 and opened.isdigit() and opened >= since:
            opened_recent += 1
    if active == 0:
        return None
    return SegmentInsight(
        segment_label=segment_label,
        region_label=region_label,
        active_total=active,
        opened_recent=opened_recent,
        recent_since=recent_since,
        source_ref=source_ref,
    )


def load_insights_csv(path: Path | str) -> dict[str, SegmentInsight]:
    """Load precomputed aggregates (one row per segment key) from CSV.

    Columns: ``segment_key,segment_label,region_label,active_total,
    opened_recent,recent_since,source_ref``. The CSV is an operational
    artifact produced from the DuckDB base and lives outside the repo;
    malformed rows raise instead of silently producing a wrong number.
    """
    insights: dict[str, SegmentInsight] = {}
    with Path(path).expanduser().open(newline="", encoding="utf-8") as handle:
        for row in csv.DictReader(handle):
            key = (row.get("segment_key") or "").strip()
            if not key:
                continue
            insights[key] = SegmentInsight(
                segment_label=row["segment_label"],
                region_label=row["region_label"],
                active_total=int(row["active_total"]),
                opened_recent=int(row["opened_recent"]),
                recent_since=date.fromisoformat(row["recent_since"].strip()),
                source_ref=row["source_ref"],
            )
    return insights


def _format_count(value: int) -> str:
    return f"{value:,}".replace(",", ".")


_MONTHS_PT = (
    "janeiro", "fevereiro", "março", "abril", "maio", "junho",
    "julho", "agosto", "setembro", "outubro", "novembro", "dezembro",
)


def draft_value_first_message(
    *,
    company_name: str,
    sender_name: str,
    sender_business: str,
    sample_leads: int,
    insight: Optional[SegmentInsight],
    fallback_message: str,
) -> tuple[str, str]:
    """Draft the value-first message, or return the approved template.

    Returns ``(message, template_id)``. The fallback is returned verbatim
    with ``aprovado_v1`` whenever the insight is absent or not usable, so
    a missing number can never leak into the text.
    """
    if insight is None or not insight.is_usable:
        return fallback_message, TEMPLATE_APROVADO_V1
    since_label = f"{_MONTHS_PT[insight.recent_since.month - 1]} de {insight.recent_since.year}"
    message = (
        f"Oi, tudo bem? Aqui é {sender_name}, do {sender_business}, "
        "de Florianópolis.\n\n"
        f"Um dado rápido do seu segmento: hoje são "
        f"{_format_count(insight.active_total)} empresas de "
        f"{insight.segment_label} ativas {insight.region_label}, e "
        f"{_format_count(insight.opened_recent)} delas abriram desde "
        f"{since_label} (base pública da Receita Federal). "
        f"Eu monto essa lista com CNPJ, telefone e e-mail conferidos.\n\n"
        f"Faz sentido eu te mandar uma amostra com {sample_leads} empresas "
        f"de {insight.segment_label} para você ver se os contatos funcionam?"
    )
    _ = company_name  # Kept for symmetry/future personalization; not stated.
    return message, TEMPLATE_VALOR_PRIMEIRO_V1


__all__ = [
    "TEMPLATE_APROVADO_V1",
    "TEMPLATE_VALOR_PRIMEIRO_V1",
    "SegmentInsight",
    "draft_value_first_message",
    "insight_from_rows",
    "load_insights_csv",
]
