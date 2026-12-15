"""Relatório de mercado local por segmento: agregação pura da base CNPJ.

Frente de rentabilização do auto-suprimento (ADR-014): vender, por
segmento/cidade, um retrato agregado das empresas ativas da região
(quantas são, onde estão, porte, aberturas recentes, cobertura de
contato). Este módulo só agrega linhas que entram por parâmetro —
nenhum número é inventado: toda contagem e percentual sai das linhas
recebidas. Dado real vem da base existente no host do operador
(DuckDB do Prospecto, competência registrada no relatório); material
de exemplo usa linhas fictícias marcadas como exemplo na renderização.

Sem rede, sem relógio escondido, saída determinística.
"""
from __future__ import annotations

from collections import Counter
from dataclasses import dataclass, field
from typing import Any, Iterable, Mapping

MAX_ROWS = 500_000
_TOP_LIMIT = 10


def _text(row: Mapping[str, Any], *keys: str) -> str:
    for key in keys:
        value = row.get(key)
        if value is not None and str(value).strip():
            return str(value).strip()
    return ""


def _truthy(value: Any) -> bool:
    if isinstance(value, bool):
        return value
    if isinstance(value, (int, float)):
        return value != 0
    return str(value or "").strip().casefold() in {"1", "true", "sim", "yes"}


def _opened_year(row: Mapping[str, Any]) -> str:
    raw = _text(row, "opened_year", "ano_abertura", "data_inicio_atividade",
                "opened_on", "abertura")
    digits = "".join(c for c in raw if c.isdigit())
    # Aceita "2024", "2024-03-01" e "01/03/2024".
    if len(digits) >= 4:
        for candidate in (digits[:4], digits[-4:]):
            if candidate[:2] in {"19", "20"}:
                return candidate
    return ""


@dataclass(frozen=True)
class MarketReport:
    """Agregados de um segmento/região, prontos para renderizar."""

    segment: str
    city: str
    total: int
    by_city: tuple[tuple[str, int], ...] = ()
    by_size: tuple[tuple[str, int], ...] = ()
    opened_by_year: tuple[tuple[str, int], ...] = ()
    with_phone: int = 0
    with_email: int = 0
    with_whatsapp_candidate: int = 0
    source: str = ""
    competence: str = ""
    example: bool = False
    notes: tuple[str, ...] = field(default_factory=tuple)

    def percent(self, part: int) -> float:
        return round(100.0 * part / self.total, 1) if self.total else 0.0

    def as_dict(self) -> dict[str, Any]:
        return {
            "segment": self.segment,
            "city": self.city,
            "total": self.total,
            "by_city": [list(item) for item in self.by_city],
            "by_size": [list(item) for item in self.by_size],
            "opened_by_year": [list(item) for item in self.opened_by_year],
            "with_phone": self.with_phone,
            "with_email": self.with_email,
            "with_whatsapp_candidate": self.with_whatsapp_candidate,
            "source": self.source,
            "competence": self.competence,
            "example": self.example,
            "notes": list(self.notes),
        }


def _top(counter: Counter[str], limit: int = _TOP_LIMIT) -> tuple[tuple[str, int], ...]:
    # Determinístico: contagem desc, nome asc no empate.
    return tuple(sorted(counter.items(), key=lambda kv: (-kv[1], kv[0]))[:limit])


def build_market_report(
    rows: Iterable[Mapping[str, Any]],
    *,
    segment: str,
    city: str = "",
    source: str = "Receita Federal - Dados Abertos do CNPJ",
    competence: str = "",
    example: bool = False,
    notes: Iterable[str] = (),
) -> MarketReport:
    """Agrega linhas de empresas (dicts) no retrato do segmento.

    Campos reconhecidos por linha (todos opcionais além da presença da
    linha): cidade/municipio/city, porte/size, ano de abertura
    (opened_year/data_inicio_atividade), telefone/phone, e-mail/email,
    whatsapp_candidate (móvel provável). Linhas sem campo contam no
    total e ficam fora da quebra correspondente — nunca são estimadas.
    """
    segment = str(segment or "").strip()
    if not segment:
        raise ValueError("segment é obrigatório")
    total = 0
    cities: Counter[str] = Counter()
    sizes: Counter[str] = Counter()
    years: Counter[str] = Counter()
    with_phone = with_email = with_whatsapp = 0
    for row in rows:
        if not isinstance(row, Mapping):
            raise ValueError("linha do relatório deve ser um objeto/dict")
        total += 1
        if total > MAX_ROWS:
            raise ValueError(f"relatório excede {MAX_ROWS} linhas")
        city_name = _text(row, "city", "cidade", "municipio", "município")
        if city_name:
            cities[city_name] += 1
        size = _text(row, "size", "porte")
        if size:
            sizes[size] += 1
        year = _opened_year(row)
        if year:
            years[year] += 1
        if _text(row, "phone", "telefone", "whatsapp"):
            with_phone += 1
        if _text(row, "email", "e-mail", "e_mail"):
            with_email += 1
        if _truthy(row.get("whatsapp_candidate")):
            with_whatsapp += 1
    if total == 0:
        raise ValueError("relatório vazio: nenhuma empresa na base recebida")
    return MarketReport(
        segment=segment,
        city=str(city or "").strip(),
        total=total,
        by_city=_top(cities),
        by_size=_top(sizes),
        opened_by_year=tuple(sorted(years.items())[-8:]),
        with_phone=with_phone,
        with_email=with_email,
        with_whatsapp_candidate=with_whatsapp,
        source=str(source or "").strip(),
        competence=str(competence or "").strip(),
        example=bool(example),
        notes=tuple(str(n).strip() for n in notes if str(n).strip()),
    )
