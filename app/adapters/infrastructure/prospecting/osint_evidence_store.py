"""SQLite persistence adapter for Prospecto OSINT evidence."""

from __future__ import annotations

import csv
import hashlib
import json
import re
import sqlite3
from collections.abc import Iterable, Mapping
from datetime import UTC, datetime, timedelta
from pathlib import Path
from typing import Any


class SQLiteOSINTEvidenceStore:
    """Append-only evidence ledger with deterministic deduplication."""

    def __init__(self, path: str | Path) -> None:
        self.path = Path(path)
        self.path.parent.mkdir(parents=True, exist_ok=True)
        self.connection = sqlite3.connect(self.path)
        self.connection.row_factory = sqlite3.Row
        self.connection.execute("PRAGMA journal_mode=WAL")
        self.connection.execute("""CREATE TABLE IF NOT EXISTS osint_company_evidence (
          evidence_id INTEGER PRIMARY KEY AUTOINCREMENT, company_id TEXT NOT NULL,
          domain TEXT NOT NULL, source_type TEXT NOT NULL, source_url TEXT NOT NULL,
          evidence_json TEXT NOT NULL, confidence REAL NOT NULL CHECK(confidence >= 0 AND confidence <= 1),
          observed_at TEXT NOT NULL, content_hash TEXT NOT NULL, fingerprint TEXT NOT NULL UNIQUE)""")
        self.connection.execute(
            "CREATE INDEX IF NOT EXISTS idx_osint_company ON osint_company_evidence(company_id)"
        )
        self.connection.execute(
            """CREATE TABLE IF NOT EXISTS prospect_field_observations (
              observation_id INTEGER PRIMARY KEY AUTOINCREMENT,
              company_id TEXT NOT NULL, establishment_id TEXT, field_name TEXT NOT NULL,
              normalized_value TEXT NOT NULL, source_value TEXT NOT NULL,
              source_id TEXT NOT NULL, source_name TEXT NOT NULL, source_family TEXT NOT NULL,
              source_url TEXT NOT NULL, source_updated_at TEXT, observed_at TEXT NOT NULL,
              confidence REAL NOT NULL CHECK(confidence >= 0 AND confidence <= 1),
              verification_method TEXT NOT NULL, metadata_json TEXT NOT NULL,
              content_hash TEXT NOT NULL, fingerprint TEXT NOT NULL UNIQUE
            )"""
        )
        self.connection.execute(
            "CREATE INDEX IF NOT EXISTS idx_field_observations_company "
            "ON prospect_field_observations(company_id, field_name)"
        )
        self.connection.execute(
            "CREATE INDEX IF NOT EXISTS idx_field_observations_source "
            "ON prospect_field_observations(source_id, observed_at)"
        )
        self.connection.execute(
            """CREATE TABLE IF NOT EXISTS prospect_source_requests (
              request_id INTEGER PRIMARY KEY AUTOINCREMENT,
              source_id TEXT NOT NULL, company_id TEXT NOT NULL,
              requested_at TEXT NOT NULL, status TEXT NOT NULL,
              retry_after_at TEXT
            )"""
        )
        self.connection.execute(
            "CREATE INDEX IF NOT EXISTS idx_source_requests_source "
            "ON prospect_source_requests(source_id, requested_at)"
        )
        self.connection.commit()

    def add(
        self,
        *,
        company_id: str,
        domain: str,
        source_type: str,
        source_url: str,
        evidence: Mapping[str, Any],
        confidence: float,
        observed_at: str | None = None,
    ) -> bool:
        if not 0 <= confidence <= 1:
            raise ValueError("confidence must be between 0 and 1")
        timestamp = observed_at or datetime.now(UTC).isoformat()
        payload = json.dumps(
            dict(evidence), ensure_ascii=False, sort_keys=True, separators=(",", ":")
        )
        content_hash = hashlib.sha256(payload.encode()).hexdigest()
        fingerprint = hashlib.sha256(
            "|".join(
                (company_id, domain, source_type, source_url, content_hash)
            ).encode()
        ).hexdigest()
        cursor = self.connection.execute(
            "INSERT OR IGNORE INTO osint_company_evidence (company_id,domain,source_type,source_url,evidence_json,confidence,observed_at,content_hash,fingerprint) VALUES (?,?,?,?,?,?,?,?,?)",
            (
                company_id,
                domain,
                source_type,
                source_url,
                payload,
                confidence,
                timestamp,
                content_hash,
                fingerprint,
            ),
        )
        self.connection.commit()
        return cursor.rowcount == 1

    def add_field_observation(
        self,
        *,
        company_id: str,
        establishment_id: str | None,
        field_name: str,
        normalized_value: str,
        source_value: str,
        source_id: str,
        source_name: str,
        source_family: str,
        source_url: str,
        source_updated_at: str | None,
        observed_at: str,
        confidence: float,
        verification_method: str,
        metadata: Mapping[str, Any] | None = None,
    ) -> bool:
        company = re.sub(r"\D", "", company_id)
        establishment = re.sub(r"\D", "", establishment_id or "")
        if len(company) != 14:
            raise ValueError("company_id must be a 14-digit CNPJ")
        if establishment and len(establishment) != 14:
            raise ValueError("establishment_id must be a 14-digit CNPJ")
        if not field_name or not normalized_value or not source_id or not source_family:
            raise ValueError("field, value, source_id and source_family are required")
        if not 0 <= confidence <= 1:
            raise ValueError("confidence must be between 0 and 1")
        metadata_json = json.dumps(
            dict(metadata or {}),
            ensure_ascii=False,
            sort_keys=True,
            separators=(",", ":"),
        )
        canonical = json.dumps(
            {
                "company_id": company,
                "establishment_id": establishment or None,
                "field_name": field_name,
                "normalized_value": normalized_value,
                "source_id": source_id,
                "source_family": source_family,
                "source_updated_at": source_updated_at,
                "source_url": source_url,
                "verification_method": verification_method,
                "metadata": json.loads(metadata_json),
            },
            ensure_ascii=False,
            sort_keys=True,
            separators=(",", ":"),
        )
        content_hash = hashlib.sha256(canonical.encode("utf-8")).hexdigest()
        fingerprint = hashlib.sha256(canonical.encode("utf-8")).hexdigest()
        cursor = self.connection.execute(
            """INSERT OR IGNORE INTO prospect_field_observations
               (company_id,establishment_id,field_name,normalized_value,source_value,
                source_id,source_name,source_family,source_url,source_updated_at,
                observed_at,confidence,verification_method,metadata_json,content_hash,fingerprint)
               VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""",
            (
                company,
                establishment or None,
                field_name,
                normalized_value,
                source_value,
                source_id,
                source_name,
                source_family,
                source_url,
                source_updated_at,
                observed_at,
                confidence,
                verification_method,
                metadata_json,
                content_hash,
                fingerprint,
            ),
        )
        self.connection.commit()
        return cursor.rowcount == 1

    def list_field_observations(
        self, company_id: str, field_name: str | None = None
    ) -> list[dict[str, Any]]:
        company = re.sub(r"\D", "", company_id)
        if field_name:
            rows = self.connection.execute(
                """SELECT * FROM prospect_field_observations
                   WHERE company_id=? AND field_name=? ORDER BY observed_at,observation_id""",
                (company, field_name),
            ).fetchall()
        else:
            rows = self.connection.execute(
                """SELECT * FROM prospect_field_observations
                   WHERE company_id=? ORDER BY field_name,observed_at,observation_id""",
                (company,),
            ).fetchall()
        return [
            {**dict(row), "metadata": json.loads(row["metadata_json"])} for row in rows
        ]

    def record_source_request(
        self,
        source_id: str,
        company_id: str,
        *,
        status: str,
        requested_at: str | None = None,
        cooldown_seconds: int = 0,
    ) -> None:
        requested = datetime.fromisoformat(
            (requested_at or datetime.now(UTC).isoformat()).replace("Z", "+00:00")
        ).astimezone(UTC)
        retry_after = (
            (requested + timedelta(seconds=cooldown_seconds)).isoformat()
            if cooldown_seconds
            else None
        )
        self.connection.execute(
            """INSERT INTO prospect_source_requests
               (source_id,company_id,requested_at,status,retry_after_at)
               VALUES (?,?,?,?,?)""",
            (
                source_id,
                re.sub(r"\D", "", company_id),
                requested.isoformat(),
                status,
                retry_after,
            ),
        )
        self.connection.commit()

    def source_request_wait_seconds(
        self, source_id: str, *, min_interval_seconds: int
    ) -> float:
        row = self.connection.execute(
            """SELECT requested_at,retry_after_at FROM prospect_source_requests
               WHERE source_id=? ORDER BY request_id DESC LIMIT 1""",
            (source_id,),
        ).fetchone()
        if row is None:
            return 0.0
        now = datetime.now(UTC)
        requested = datetime.fromisoformat(row["requested_at"].replace("Z", "+00:00"))
        due = requested + timedelta(seconds=min_interval_seconds)
        if row["retry_after_at"]:
            due = max(
                due,
                datetime.fromisoformat(row["retry_after_at"].replace("Z", "+00:00")),
            )
        return max(0.0, (due - now).total_seconds())

    def has_recent_source_request(
        self, company_id: str, source_id: str, *, within_days: int = 30
    ) -> bool:
        row = self.connection.execute(
            """SELECT requested_at,status FROM prospect_source_requests
               WHERE company_id=? AND source_id=?
               ORDER BY request_id DESC LIMIT 1""",
            (re.sub(r"\D", "", company_id), source_id),
        ).fetchone()
        if row is None or not str(row["status"]).startswith("200"):
            return False
        try:
            requested = datetime.fromisoformat(
                row["requested_at"].replace("Z", "+00:00")
            )
        except ValueError:
            return False
        age = datetime.now(UTC) - requested.astimezone(UTC)
        return timedelta(0) <= age <= timedelta(days=within_days)

    def has_recent_field_source(
        self, company_id: str, source_id: str, *, within_days: int = 30
    ) -> bool:
        row = self.connection.execute(
            """SELECT observed_at FROM prospect_field_observations
               WHERE company_id=? AND source_id=? ORDER BY observed_at DESC LIMIT 1""",
            (re.sub(r"\D", "", company_id), source_id),
        ).fetchone()
        if row is None:
            return False
        try:
            observed = datetime.fromisoformat(row["observed_at"].replace("Z", "+00:00"))
        except ValueError:
            return False
        age = datetime.now(UTC) - observed.astimezone(UTC)
        return timedelta(0) <= age <= timedelta(days=within_days)

    def list_for_company(self, company_id: str) -> list[dict[str, Any]]:
        rows = self.connection.execute(
            "SELECT * FROM osint_company_evidence WHERE company_id=? ORDER BY evidence_id",
            (re.sub(r"\D", "", company_id),),
        ).fetchall()
        return [
            {**dict(row), "evidence": json.loads(row["evidence_json"])} for row in rows
        ]

    def count_for_company(self, company_id: str) -> int:
        row = self.connection.execute(
            "SELECT COUNT(*) AS n FROM osint_company_evidence WHERE company_id=?",
            (re.sub(r"\D", "", company_id),),
        ).fetchone()
        return int(row["n"])

    def export_csv(self, path: str | Path, company_ids: Iterable[str]) -> Path:
        output = Path(path)
        if output.exists():
            raise FileExistsError(f"output already exists: {output}")
        ids = tuple(dict.fromkeys(re.sub(r"\D", "", value) for value in company_ids))
        output.parent.mkdir(parents=True, exist_ok=True)
        fields = (
            "company_id",
            "domain",
            "source_type",
            "source_url",
            "confidence",
            "observed_at",
            "content_hash",
            "evidence_json",
        )
        with output.open("x", encoding="utf-8", newline="") as handle:
            writer = csv.DictWriter(handle, fieldnames=fields)
            writer.writeheader()
            for offset in range(0, len(ids), 500):
                batch = ids[offset : offset + 500]
                placeholders = ",".join("?" for _ in batch)
                if not batch:
                    continue
                rows = self.connection.execute(
                    f"SELECT {','.join(fields)} FROM osint_company_evidence "
                    f"WHERE company_id IN ({placeholders}) ORDER BY company_id,evidence_id",
                    batch,
                )
                for row in rows:
                    item = dict(row)
                    for key, value in item.items():
                        if isinstance(value, str) and value.startswith(
                            ("=", "+", "-", "@", "\t", "\r")
                        ):
                            item[key] = "'" + value
                    writer.writerow(item)
        return output

    def close(self) -> None:
        self.connection.close()
