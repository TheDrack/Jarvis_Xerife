"""Deterministic, auditable stratified samples for human prospect review."""
from __future__ import annotations

import csv
import hashlib
import json
from collections import Counter
from collections.abc import Iterable
from dataclasses import dataclass
from datetime import UTC, datetime
from pathlib import Path

REVIEW_FIELDS = (
    "revisao_status", "revisao_criterio", "revisao_responsavel", "revisao_em",
    "decisao_comercial", "observacoes", "contato_autorizado", "proximo_passo",
)
DEFAULT_CITY_ORDER = ("FLORIANOPOLIS", "PALHOCA", "SAO JOSE", "BIGUACU")
_FORMULA_PREFIXES = ("=", "+", "-", "@", "\t", "\r")


@dataclass(frozen=True)
class ReviewSampleReport:
    selected_rows: int
    cities: dict[str, int]
    distinct_sectors: int
    with_phone: int
    with_email: int
    output_csv: Path
    manifest_json: Path


def _sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def _contact_rank(row: dict[str, str]) -> int:
    phone = bool(row.get("telefone_ligacao") or row.get("telefone_whatsapp"))
    email = bool(row.get("email"))
    return 0 if phone and email else 1 if phone else 2 if email else 3


def _csv_safe(value: str) -> str:
    return "'" + value if value.startswith(_FORMULA_PREFIXES) else value


def _score(value: str) -> float:
    try:
        return float(value or 0)
    except (TypeError, ValueError):
        return 0.0


def _candidate_key(row: dict[str, str]) -> tuple:
    return (
        _contact_rank(row),
        -_score(row.get("score_fit", "")),
        -_score(row.get("confianca", "")),
        (row.get("empresa") or "").casefold(),
        row.get("cnpj", ""),
    )


def _select_rows(
    rows: list[dict[str, str]], *, sample_size: int, per_city: int,
    city_order: Iterable[str] | None,
) -> tuple[list[dict[str, str]], dict[str, int]]:
    if sample_size < 1 or per_city < 1 or sample_size % per_city:
        raise ValueError("sample_size must be a positive multiple of per_city")
    required_cities = tuple(city_order or DEFAULT_CITY_ORDER[: sample_size // per_city])
    if len(required_cities) != sample_size // per_city or len(set(required_cities)) != len(required_cities):
        raise ValueError("city_order must contain exactly one unique city per quota")

    # Keep one deterministic row per company identity before any stratification.
    by_cnpj: dict[str, dict[str, str]] = {}
    for row in rows:
        cnpj = "".join(ch for ch in str(row.get("cnpj", "")) if ch.isdigit())
        city = str(row.get("cidade", "")).strip().upper()
        sector = " ".join(str(row.get("setor", "")).split())
        if len(cnpj) != 14 or not city or not sector:
            continue
        normalized = dict(row)
        normalized["cnpj"] = cnpj
        normalized["cidade"] = city
        normalized["setor"] = sector
        current = by_cnpj.get(cnpj)
        if current is None or _candidate_key(normalized) < _candidate_key(current):
            by_cnpj[cnpj] = normalized

    by_city: dict[str, list[dict[str, str]]] = {
        city: sorted((row for row in by_cnpj.values() if row["cidade"] == city), key=_candidate_key)
        for city in required_cities
    }
    selected: list[dict[str, str]] = []
    used_sectors: set[str] = set()
    counts = {city: 0 for city in required_cities}

    # Round-robin avoids consuming all rare sectors in one city before others.
    for _ in range(per_city):
        for city in required_cities:
            candidate = next((row for row in by_city[city] if row["setor"].casefold() not in used_sectors and row["cnpj"] not in {x["cnpj"] for x in selected}), None)
            if candidate is None:
                raise ValueError(
                    f"cannot satisfy review quotas with unique sectors: city={city}, "
                    f"selected={len(selected)}, required={sample_size}"
                )
            selected.append(candidate)
            used_sectors.add(candidate["setor"].casefold())
            counts[city] += 1
    if len(selected) != sample_size or len(used_sectors) != sample_size:
        raise ValueError("cannot satisfy sample size and unique sectors")
    return selected, counts


def generate_review_sample(
    source_csv: str | Path,
    output_csv: str | Path,
    manifest_json: str | Path,
    *,
    sample_size: int = 20,
    per_city: int = 5,
    city_order: Iterable[str] | None = None,
    generated_at: datetime | None = None,
) -> ReviewSampleReport:
    source, output, manifest = Path(source_csv), Path(output_csv), Path(manifest_json)
    if output.resolve() == manifest.resolve():
        raise ValueError("review CSV and manifest paths must be different")
    if output.exists() or manifest.exists():
        raise FileExistsError(
            f"review output already exists: {output} or {manifest}; choose new paths"
        )
    with source.open("r", encoding="utf-8-sig", newline="") as handle:
        reader = csv.DictReader(handle)
        required = {"cnpj", "cidade", "setor", "empresa"}
        missing = required - set(reader.fieldnames or ())
        if missing:
            raise ValueError(f"campaign CSV missing required columns: {', '.join(sorted(missing))}")
        rows = list(reader)
        input_fields = list(reader.fieldnames or ())

    selected, city_counts = _select_rows(
        rows, sample_size=sample_size, per_city=per_city, city_order=city_order,
    )
    fields = input_fields + [field for field in REVIEW_FIELDS if field not in input_fields]
    for row in selected:
        row.update({
            "revisao_status": "pendente",
            "revisao_criterio": "validar existência, aderência comercial, contato institucional e legitimidade do contato",
            "revisao_responsavel": "",
            "revisao_em": "",
            "decisao_comercial": "",
            "observacoes": "",
            "contato_autorizado": "não",
            "proximo_passo": "revisar dados e base legal; não contatar antes de aprovação explícita",
        })
        for field, value in tuple(row.items()):
            if isinstance(value, str):
                row[field] = _csv_safe(value)

    output.parent.mkdir(parents=True, exist_ok=True)
    manifest.parent.mkdir(parents=True, exist_ok=True)
    with output.open("w", encoding="utf-8", newline="") as handle:
        writer = csv.DictWriter(handle, fieldnames=fields, lineterminator="\n")
        writer.writeheader()
        writer.writerows(selected)

    timestamp = (generated_at or datetime.now(UTC)).astimezone(UTC)
    sectors = {row["setor"].casefold() for row in selected}
    phone_count = sum(bool(row.get("telefone_ligacao") or row.get("telefone_whatsapp")) for row in selected)
    email_count = sum(bool(row.get("email")) for row in selected)
    suppression = Counter(row.get("contato_supressao_status", "ausente") for row in selected)
    audit = {
        "sample_id": f"prospect-review-{timestamp.strftime('%Y%m%dT%H%M%SZ')}",
        "generated_at": timestamp.isoformat(),
        "source_csv": source.name,
        "source_sha256": _sha256(source),
        "output_csv": output.name,
        "output_sha256": _sha256(output),
        "selection": "deterministic round-robin city quotas; one company per CNPJ; unique primary-sector description; contact completeness then fit/confidence score and company name",
        "sample_size": sample_size,
        "per_city_quota": per_city,
        "selected_rows": len(selected),
        "cities": city_counts,
        "distinct_sectors": len(sectors),
        "with_phone": phone_count,
        "with_email": email_count,
        "suppression_statuses": dict(suppression),
        "contact_authorized": False,
        "limitations": [
            "This is a stratified validation sample, not a commercial priority ranking.",
            "Registry data does not establish purchase intent or a lawful basis for outreach.",
            "No contact is authorized by this file; human review and a separately recorded legal basis are required before outreach.",
        ],
    }
    manifest.write_text(json.dumps(audit, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    return ReviewSampleReport(len(selected), city_counts, len(sectors), phone_count, email_count, output, manifest)


__all__ = ["ReviewSampleReport", "generate_review_sample"]
