"""Point lookup of exact establishment fields in the materialized Receita snapshot."""

from __future__ import annotations

import re
from datetime import UTC, datetime
from pathlib import Path
from typing import Any

from app.adapters.infrastructure.prospecting.cnpj_open_data import DATASET_URL

_STATUS = {
    "01": "Nula",
    "02": "Ativa",
    "03": "Suspensa",
    "04": "Inapta",
    "08": "Baixada",
}


def _normalise_phone(ddd: Any, number: Any) -> str | None:
    digits = re.sub(r"\D", "", f"{ddd or ''}{number or ''}")
    if len(digits) not in (10, 11):
        return None
    if digits[:2][0] == "0" or digits[2] == "0":
        return None
    return f"+55{digits}"


class CnpjSnapshotProvider:
    """Read-only exact-CNPJ lookup; source timestamp is the monthly dataset reference."""

    SOURCE_ID = "receita_federal_cnpj_open_data"
    SOURCE_NAME = "Receita Federal - Dados Abertos do CNPJ"
    SOURCE_FAMILY = "public_registry"

    def __init__(self, database: str | Path) -> None:
        self.database = Path(database)
        if not self.database.is_file():
            raise FileNotFoundError(
                f"CNPJ snapshot database not found: {self.database}"
            )
        import duckdb

        self.connection = duckdb.connect(str(self.database), read_only=True)
        match = re.search(r"(20\d{2})-(\d{2})", self.database.name)
        self.reference_month = f"{match.group(1)}-{match.group(2)}" if match else None

    def fetch(self, cnpj: str, *, now: datetime | None = None) -> dict[str, Any]:
        digits = re.sub(r"\D", "", str(cnpj))
        if len(digits) != 14:
            raise ValueError("CNPJ snapshot lookup requires 14 digits")
        return self.fetch_many([digits], now=now).get(digits, {})

    def fetch_many(
        self, cnpjs: list[str] | tuple[str, ...], *, now: datetime | None = None
    ) -> dict[str, dict[str, Any]]:
        """Resolve a batch with one DuckDB join rather than one table scan per CNPJ."""
        selected = list(
            dict.fromkeys(
                re.sub(r"\D", "", str(value))
                for value in cnpjs
                if len(re.sub(r"\D", "", str(value))) == 14
            )
        )
        if not selected:
            return {}
        self.connection.execute(
            "CREATE TEMP TABLE IF NOT EXISTS prospect_selected_cnpjs (cnpj VARCHAR)"
        )
        self.connection.execute("DELETE FROM prospect_selected_cnpjs")
        self.connection.executemany(
            "INSERT INTO prospect_selected_cnpjs VALUES (?)",
            [(value,) for value in selected],
        )
        rows = self.connection.execute(
            """SELECT e.cnpj_basico || e.cnpj_ordem || e.cnpj_dv AS cnpj,
                      e.nome_fantasia, e.situacao_cadastral,
                      e.tipo_logradouro, e.logradouro, e.numero, e.complemento,
                      e.bairro, e.cep, e.uf, m.nome AS municipio,
                      e.ddd1, e.telefone1, e.ddd2, e.telefone2,
                      e.correio_eletronico, e.cnae_principal, c.razao_social
                 FROM establishments e
                 JOIN prospect_selected_cnpjs selected
                   ON selected.cnpj = e.cnpj_basico || e.cnpj_ordem || e.cnpj_dv
                 LEFT JOIN municipalities m ON m.codigo = e.municipio
                 LEFT JOIN companies c ON c.cnpj_basico = e.cnpj_basico"""
        ).fetchall()
        observed_at = (now or datetime.now(UTC)).astimezone(UTC).isoformat()
        results = {}
        for row in rows:
            (
                returned_cnpj,
                trade_name,
                status_code,
                street_type,
                street,
                number,
                complement,
                neighborhood,
                postal_code,
                state,
                city,
                ddd1,
                phone1,
                ddd2,
                phone2,
                email,
                cnae,
                legal_name,
            ) = row
            digits = re.sub(r"\D", "", returned_cnpj or "")
            if len(digits) != 14:
                continue
            address = " ".join(
                str(value).strip()
                for value in (street_type, street, number, complement, neighborhood)
                if value and str(value).strip()
            )
            phones = []
            for ddd, phone in ((ddd1, phone1), (ddd2, phone2)):
                value = _normalise_phone(ddd, phone)
                if value and value not in phones:
                    phones.append(value)
            values = {
                "legal_name": legal_name,
                "trade_name": trade_name,
                "registration_status": _STATUS.get(
                    str(status_code or ""), str(status_code or "")
                ),
                "address": address,
                "postal_code": postal_code,
                "city": city,
                "state": state,
                "primary_cnae": cnae,
                "email": email,
            }
            results[digits] = {
                "source_id": self.SOURCE_ID,
                "source_name": self.SOURCE_NAME,
                "source_family": self.SOURCE_FAMILY,
                "source_url": DATASET_URL,
                "source_updated_at": None,
                "observed_at": observed_at,
                "verification_method": "exact_establishment_monthly_snapshot",
                "confidence": 0.95,
                "establishment_id": digits,
                "metadata": {
                    "dataset_reference_month": self.reference_month,
                    "freshness_basis": "dataset_reference_month"
                    if self.reference_month
                    else "unknown",
                    "establishment_cnpj": digits,
                    "dataset_store": self.database.name,
                    "registry_status_code": status_code,
                },
                "fields": {
                    key: str(value).strip()
                    for key, value in values.items()
                    if value is not None and str(value).strip()
                },
                "additional_phones": phones,
            }
        return results

    def close(self) -> None:
        self.connection.close()
