"""Export-time enrichment of campaign rows with official CNPJ contacts.

Contact values stay outside ProspectCompany. This service records provenance,
consults the outreach suppression database when available, and never sends.
"""

from __future__ import annotations

import csv
import hashlib
import json
import os
import re
import sqlite3
from collections import defaultdict
from dataclasses import dataclass
from datetime import UTC, datetime
from pathlib import Path

CONTACT_COLUMNS = (
    "telefone_ligacao",
    "telefone_whatsapp",
    "email",
    "telefone_nao_normalizado",
    "email_invalido",
    "contato_fonte",
    "contato_fonte_cnpjs",
    "contato_telefone_origens",
    "contato_email_origens",
    "contato_dataset_store",
    "contato_coletado_em",
    "contato_supressao_status",
)
_EMAIL_PATTERN = re.compile(r"^[^\s@]+@[^\s@]+\.[^\s@]+$")
_FORMULA_PREFIXES = ("=", "+", "-", "@", "\t", "\r")


@dataclass(frozen=True)
class ContactEnrichmentReport:
    companies: int
    matched_companies: int
    with_phone: int
    with_email: int
    suppressed_phone: int
    suppressed_email: int
    invalid_phones: int
    invalid_emails: int
    outreach_db_checked: bool
    output_path: Path


def _digits(value: object) -> str:
    return "".join(character for character in str(value or "") if character.isdigit())


def _normalize_phone(ddd: object, number: object) -> str | None:
    area, local = _digits(ddd), _digits(number)
    if (
        len(area) != 2
        or len(local) not in (8, 9)
        or area.startswith("0")
        or local.startswith("0")
    ):
        return None
    return f"+55{area}{local}"


def _normalize_email(value: object) -> str | None:
    email = str(value or "").strip().casefold()
    return (
        email
        if email and len(email) <= 254 and _EMAIL_PATTERN.fullmatch(email)
        else None
    )


def _destination_hash(value: str) -> str:
    return hashlib.sha256(value.strip().casefold().encode("utf-8")).hexdigest()


def _csv_safe(value: str) -> str:
    """Prevent external contact data from becoming a spreadsheet formula."""
    return "'" + value if value.startswith(_FORMULA_PREFIXES) else value


def resolve_outreach_database(explicit: str | Path | None = None) -> Path | None:
    """Resolve a configured suppression database; explicit missing paths fail closed."""
    configured = explicit or os.environ.get("JARVIS_PROSPECTO_OUTREACH_DB", "").strip()
    if configured:
        path = Path(configured).expanduser()
        if not path.is_file():
            raise FileNotFoundError(f"outreach suppression database not found: {path}")
        return path
    defaults = (
        Path.home() / ".local" / "share" / "jarvis" / "prospecto" / "outreach.sqlite3",
        Path(
            "/data/data/com.termux/files/home/.local/share/jarvis/prospecto/outreach.sqlite3"
        ),
    )
    return next((path for path in defaults if path.is_file()), None)


def _load_blocks(
    database: Path | None,
) -> tuple[dict[str, list[tuple[str, str]]], bool]:
    if database is None:
        return {}, False
    if not database.is_file():
        raise FileNotFoundError(f"outreach suppression database not found: {database}")
    connection = sqlite3.connect(f"file:{database.resolve()}?mode=ro", uri=True)
    try:
        rows = connection.execute(
            "SELECT company_id, channel, destination_hash FROM outreach_blocks"
        ).fetchall()
    finally:
        connection.close()
    blocks: dict[str, list[tuple[str, str]]] = {}
    for company_id, channel, destination_hash in rows:
        company_key = str(company_id).strip()
        block = (str(channel), str(destination_hash or ""))
        blocks.setdefault(company_key, []).append(block)
        normalized_cnpj = _digits(company_key)
        if len(normalized_cnpj) in (8, 14) and normalized_cnpj != company_key:
            blocks.setdefault(normalized_cnpj, []).append(block)
    return blocks, True


def _is_blocked(
    blocks: dict[str, list[tuple[str, str]]],
    company_ids: tuple[str, ...],
    channel: str,
    destination: str,
) -> bool:
    digest = _destination_hash(destination)
    return any(
        blocked_channel in (channel, "*")
        and (not blocked_hash or blocked_hash == digest)
        for company_id in company_ids
        for blocked_channel, blocked_hash in blocks.get(company_id, ())
    )


def _load_active_contacts(
    connection, cnpj_bases: tuple[str, ...]
) -> dict[str, list[tuple]]:
    """Fetch all campaign establishments in one DuckDB join, not N point queries."""
    if not cnpj_bases:
        return {}
    connection.execute(
        "CREATE TEMP TABLE campaign_cnpj_bases AS SELECT unnest(?) AS cnpj_basico",
        [list(cnpj_bases)],
    )
    cursor = connection.execute(
        """SELECT e.cnpj_basico, e.cnpj_ordem, e.cnpj_dv, e.matriz_filial,
                  e.ddd1, e.telefone1, e.ddd2, e.telefone2, e.correio_eletronico
             FROM establishments e
             INNER JOIN campaign_cnpj_bases b ON b.cnpj_basico = e.cnpj_basico
            WHERE e.situacao_cadastral = '02'
            ORDER BY e.cnpj_basico,
                     CASE WHEN e.matriz_filial = '1' THEN 0 ELSE 1 END,
                     e.cnpj_ordem, e.cnpj_dv"""
    )
    grouped: dict[str, list[tuple]] = defaultdict(list)
    while batch := cursor.fetchmany(8192):
        for row in batch:
            grouped[row[0]].append(row[1:])
    connection.execute("DROP TABLE campaign_cnpj_bases")
    return dict(grouped)


def enrich_campaign_csv(
    campaign_csv: Path | str,
    store_database: Path | str,
    output_csv: Path | str,
    *,
    outreach_db: Path | str | None = None,
    collected_at: datetime | None = None,
    overwrite: bool = False,
) -> ContactEnrichmentReport:
    """Write an enriched copy of a campaign CSV; the source file is never changed."""
    source_path, store_path, output_path = (
        Path(campaign_csv),
        Path(store_database),
        Path(output_csv),
    )
    if source_path.resolve() == output_path.resolve():
        raise ValueError("input and output campaign CSV paths must be different")
    if output_path.exists() and not overwrite:
        raise FileExistsError(
            f"enriched output already exists: {output_path}; choose another path or set overwrite=True"
        )
    suppression_path = Path(outreach_db) if outreach_db is not None else None
    blocks, suppression_checked = _load_blocks(suppression_path)
    reference = (collected_at or datetime.now(UTC)).astimezone(UTC)
    with source_path.open("r", encoding="utf-8-sig", newline="") as source:
        reader = csv.DictReader(source)
        if not reader.fieldnames or "cnpj" not in reader.fieldnames:
            raise ValueError("campaign CSV must contain a 'cnpj' column")
        fieldnames = list(reader.fieldnames)
        fieldnames.extend(
            column for column in CONTACT_COLUMNS if column not in fieldnames
        )
        input_rows = list(reader)
    import duckdb

    connection = duckdb.connect(str(store_path), read_only=True)
    companies = matched = with_phone = with_email = 0
    suppressed_phone = suppressed_email = invalid_phones = invalid_emails = 0
    cnpj_bases = tuple(
        dict.fromkeys(
            _digits(row.get("cnpj"))[:8]
            for row in input_rows
            if len(_digits(row.get("cnpj"))) == 14
        )
    )
    output_path.parent.mkdir(parents=True, exist_ok=True)
    try:
        contacts_by_base = _load_active_contacts(connection, cnpj_bases)
        with output_path.open(
            "w" if overwrite else "x", encoding="utf-8", newline=""
        ) as target:
            writer = csv.DictWriter(target, fieldnames=fieldnames, lineterminator="\n")
            writer.writeheader()
            for original in input_rows:
                companies += 1
                row, cnpj = dict(original), _digits(original.get("cnpj"))
                phones, emails, bad_phones, bad_emails, source_cnpjs = (
                    [],
                    [],
                    [],
                    [],
                    [],
                )
                phone_sources: dict[str, set[str]] = defaultdict(set)
                email_sources: dict[str, set[str]] = defaultdict(set)
                if len(cnpj) == 14:
                    establishments = contacts_by_base.get(cnpj[:8], ())
                    matched += int(bool(establishments))
                    for (
                        order,
                        dv,
                        _kind,
                        ddd1,
                        phone1,
                        ddd2,
                        phone2,
                        email,
                    ) in establishments:
                        establishment_cnpj = (
                            f"{cnpj[:8]}{_digits(order).zfill(4)}{_digits(dv).zfill(2)}"
                        )
                        found_contact = False
                        for ddd, number in ((ddd1, phone1), (ddd2, phone2)):
                            if not _digits(number):
                                continue
                            normalized = _normalize_phone(ddd, number)
                            if normalized is None:
                                bad_phones.append(
                                    f"{str(ddd or '').strip()} {str(number or '').strip()}".strip()
                                )
                            else:
                                found_contact = True
                                phone_sources[normalized].add(establishment_cnpj)
                                if normalized not in phones:
                                    phones.append(normalized)
                        if str(email or "").strip():
                            normalized_email = _normalize_email(email)
                            if normalized_email is None:
                                bad_emails.append(str(email).strip())
                            else:
                                found_contact = True
                                email_sources[normalized_email].add(establishment_cnpj)
                                if normalized_email not in emails:
                                    emails.append(normalized_email)
                        if found_contact and establishment_cnpj not in source_cnpjs:
                            source_cnpjs.append(establishment_cnpj)
                root_ids = (cnpj, cnpj[:8]) if len(cnpj) == 14 else ()
                phone_allowed = [
                    value
                    for value in phones
                    if not _is_blocked(
                        blocks,
                        tuple(dict.fromkeys((*root_ids, *phone_sources[value]))),
                        "phone",
                        value,
                    )
                ]
                whatsapp_allowed = [
                    value
                    for value in phones
                    if not _is_blocked(
                        blocks,
                        tuple(dict.fromkeys((*root_ids, *phone_sources[value]))),
                        "whatsapp",
                        value,
                    )
                ]
                email_allowed = [
                    value
                    for value in emails
                    if not _is_blocked(
                        blocks,
                        tuple(dict.fromkeys((*root_ids, *email_sources[value]))),
                        "email",
                        value,
                    )
                ]
                phone_blocked = len(phone_allowed) != len(phones) or len(
                    whatsapp_allowed
                ) != len(phones)
                email_blocked = len(email_allowed) != len(emails)
                suppressed_phone += int(phone_blocked)
                suppressed_email += int(email_blocked)
                invalid_phones += len(bad_phones)
                invalid_emails += len(bad_emails)
                with_phone += int(bool(phone_allowed or whatsapp_allowed))
                with_email += int(bool(email_allowed))
                row.update(
                    {
                        "telefone_ligacao": _csv_safe(";".join(phone_allowed)),
                        "telefone_whatsapp": _csv_safe(";".join(whatsapp_allowed)),
                        "email": _csv_safe(";".join(email_allowed)),
                        "telefone_nao_normalizado": _csv_safe(
                            ";".join(dict.fromkeys(bad_phones))
                        ),
                        "email_invalido": _csv_safe(
                            ";".join(dict.fromkeys(bad_emails))
                        ),
                        "contato_fonte": "receita_federal_cnpj_open_data",
                        "contato_fonte_cnpjs": _csv_safe(";".join(source_cnpjs)),
                        "contato_telefone_origens": json.dumps(
                            {
                                value: sorted(phone_sources[value])
                                for value in sorted(
                                    set(phone_allowed) | set(whatsapp_allowed)
                                )
                            },
                            ensure_ascii=False,
                            sort_keys=True,
                        ),
                        "contato_email_origens": json.dumps(
                            {
                                value: sorted(email_sources[value])
                                for value in email_allowed
                            },
                            ensure_ascii=False,
                            sort_keys=True,
                        ),
                        "contato_dataset_store": _csv_safe(store_path.name),
                        "contato_coletado_em": reference.isoformat(),
                        "contato_supressao_status": (
                            "bloqueio_aplicado"
                            if phone_blocked or email_blocked
                            else "sem_bloqueio_registrado"
                            if suppression_checked
                            else "nao_verificado"
                        ),
                    }
                )
                writer.writerow(row)
    finally:
        connection.close()
    return ContactEnrichmentReport(
        companies,
        matched,
        with_phone,
        with_email,
        suppressed_phone,
        suppressed_email,
        invalid_phones,
        invalid_emails,
        suppression_checked,
        output_path,
    )


__all__ = [
    "CONTACT_COLUMNS",
    "ContactEnrichmentReport",
    "enrich_campaign_csv",
    "resolve_outreach_database",
]
