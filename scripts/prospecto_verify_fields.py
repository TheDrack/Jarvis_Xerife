"""Verify selected Prospecto attributes against additional public sources."""

from __future__ import annotations

import argparse
import csv
import hashlib
import json
import sys
import time
from pathlib import Path

import httpx

ROOT = Path(__file__).resolve().parents[1]
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))

from app.adapters.infrastructure.prospecting.cnpj_snapshot_provider import (  # noqa: E402
    CnpjSnapshotProvider,
)
from app.adapters.infrastructure.prospecting.osint_evidence_store import (  # noqa: E402
    SQLiteOSINTEvidenceStore,
)
from app.adapters.infrastructure.prospecting.osint_network import (  # noqa: E402
    SystemDNSResolver,
)
from app.application.prospecting.field_verification import (  # noqa: E402
    CnpjWsPublicProvider,
    FieldVerificationService,
    WebsiteContactObserver,
)


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="Field-level source verification; preserves conflicts and never overwrites source CSV."
    )
    parser.add_argument("--input", required=True, help="Prospecto contacts CSV")
    parser.add_argument(
        "--store", required=True, help="append-only OSINT SQLite evidence DB"
    )
    parser.add_argument("--out", required=True, help="new JSON assessment report")
    parser.add_argument(
        "--assessment-csv", help="optional CSV with one row per company/field"
    )
    parser.add_argument(
        "--cnpj-store",
        help="local DuckDB Receita snapshot for exact-establishment verification",
    )
    parser.add_argument(
        "--limit", type=int, default=20, help="companies to process; default 20"
    )
    parser.add_argument(
        "--offset",
        type=int,
        default=0,
        help="zero-based CSV row offset for resumable batches",
    )
    parser.add_argument(
        "--cnpjws",
        action="store_true",
        help="query CNPJ.ws public API (3 requests/minute)",
    )
    parser.add_argument(
        "--website",
        action="store_true",
        help="inspect declared company websites and same-origin contact pages",
    )
    parser.add_argument("--cnpjws-interval-seconds", type=float, default=21.0)
    parser.add_argument(
        "--refresh-days",
        type=int,
        default=30,
        help="skip CNPJ.ws records queried within this period",
    )
    return parser


def _write_assessment_csv(path: str, report: dict) -> None:
    fields = [
        "company_id",
        "scope",
        "establishment_id",
        "field_name",
        "status",
        "recommended_value",
        "recommended_values_json",
        "automatic_replacement_allowed",
        "independent_source_families",
        "stale_observation_count",
        "unknown_age_observation_count",
        "unverified_observation_count",
        "candidates_json",
    ]
    with open(path, "x", encoding="utf-8", newline="") as handle:
        writer = csv.DictWriter(handle, fieldnames=fields, lineterminator="\n")
        writer.writeheader()

        def emit(
            company_id: str, scope: str, establishment_id: str | None, assessments: dict
        ) -> None:
            for field_name, assessment in assessments.items():
                row = {
                    "company_id": company_id,
                    "scope": scope,
                    "establishment_id": establishment_id or "",
                    "field_name": field_name,
                    "status": assessment.get("status"),
                    "recommended_value": assessment.get("recommended_value"),
                    "recommended_values_json": json.dumps(
                        assessment.get("recommended_values"), ensure_ascii=False
                    ),
                    "automatic_replacement_allowed": assessment.get(
                        "automatic_replacement_allowed"
                    ),
                    "independent_source_families": assessment.get(
                        "independent_source_families"
                    ),
                    "stale_observation_count": assessment.get(
                        "stale_observation_count"
                    ),
                    "unknown_age_observation_count": assessment.get(
                        "unknown_age_observation_count"
                    ),
                    "unverified_observation_count": assessment.get(
                        "unverified_observation_count"
                    ),
                    "candidates_json": json.dumps(
                        assessment["candidates"], ensure_ascii=False, sort_keys=True
                    ),
                }
                for key, value in row.items():
                    if isinstance(value, str) and value.startswith(
                        ("=", "+", "-", "@", "\t", "\r")
                    ):
                        row[key] = "'" + value
                writer.writerow(row)

        for company in report["companies"]:
            emit(company["company_id"], "company", None, company["fields"])
            for establishment_id, assessments in company.get(
                "establishments", {}
            ).items():
                emit(
                    company["company_id"],
                    "establishment",
                    establishment_id,
                    assessments,
                )


def main(argv: list[str] | None = None) -> int:
    args = build_parser().parse_args(argv)
    if (
        args.limit < 1
        or args.offset < 0
        or args.refresh_days < 0
        or args.cnpjws_interval_seconds < 20
    ):
        print(
            "erro: limite inválido; CNPJ.ws exige intervalo mínimo de 20 segundos",
            file=sys.stderr,
        )
        return 2
    if not Path(args.input).is_file():
        print(f"erro: CSV não encontrado: {args.input}", file=sys.stderr)
        return 2
    for output in (args.out, args.assessment_csv):
        if output and Path(output).exists():
            print(f"erro: saída já existe: {output}", file=sys.stderr)
            return 2

    with open(args.input, encoding="utf-8-sig", newline="") as handle:
        all_rows = list(csv.DictReader(handle))
    rows = all_rows[args.offset : args.offset + args.limit]
    if not rows or "cnpj" not in rows[0]:
        print("erro: CSV sem linhas ou sem coluna cnpj", file=sys.stderr)
        return 2

    store = SQLiteOSINTEvidenceStore(args.store)
    http = httpx.Client(
        timeout=12.0,
        follow_redirects=False,
        headers={
            "User-Agent": "Jarvis-Prospecto-OSINT/1.1 (+passive public business data verification)"
        },
    )
    try:
        service = FieldVerificationService(store)
        imported = service.import_receita_contacts_csv(
            args.input, limit=args.limit, offset=args.offset
        )
        provider_results = website_results = snapshot_results = []
        snapshot_inserted = 0
        if args.cnpj_store:
            snapshot_provider = CnpjSnapshotProvider(args.cnpj_store)
            snapshot_results = []
            try:
                selected_cnpjs = [
                    "".join(ch for ch in str(row.get("cnpj") or "") if ch.isdigit())
                    for row in rows
                ]
                snapshot_map = snapshot_provider.fetch_many(selected_cnpjs)
                for cnpj in selected_cnpjs:
                    result = snapshot_map.get(cnpj)
                    if result:
                        snapshot_inserted += service.import_source_result(
                            cnpj, result, default_confidence=0.95
                        )
                        snapshot_results.append(
                            {
                                "company_id": cnpj,
                                "status": "found",
                                "fields_received": len(result.get("fields", {}))
                                + len(result.get("additional_phones", [])),
                            }
                        )
                    else:
                        snapshot_results.append(
                            {"company_id": cnpj, "status": "not_found"}
                        )
            finally:
                snapshot_provider.close()
        if args.cnpjws:
            provider = CnpjWsPublicProvider(
                http, min_interval_seconds=args.cnpjws_interval_seconds
            )
            provider_results = []
            for row in rows:
                cnpj = "".join(ch for ch in str(row.get("cnpj") or "") if ch.isdigit())
                if len(cnpj) != 14 or (
                    store.has_recent_field_source(
                        cnpj, "cnpjws_public_api", within_days=args.refresh_days
                    )
                    or store.has_recent_source_request(
                        cnpj, "cnpjws_public_api", within_days=args.refresh_days
                    )
                ):
                    continue
                wait = store.source_request_wait_seconds(
                    "cnpjws_public_api", min_interval_seconds=21
                )
                if wait:
                    time.sleep(wait)
                result = provider.fetch(cnpj)
                status_code = provider.last_status_code
                store.record_source_request(
                    "cnpjws_public_api",
                    cnpj,
                    status=(
                        str(status_code)
                        if result and status_code is not None
                        else f"{status_code}_empty"
                        if status_code is not None
                        else "network_or_payload_error"
                    ),
                    cooldown_seconds=60 if status_code == 429 else 0,
                )
                if result:
                    service.import_cnpjws_result(cnpj, result)
                    provider_results.append(
                        {
                            "company_id": cnpj,
                            "http_status": status_code,
                            "fields_received": len(result.get("fields", {}))
                            + len(result.get("additional_phones", [])),
                            "source_updated_at": result.get("source_updated_at"),
                        }
                    )
                else:
                    provider_results.append(
                        {
                            "company_id": cnpj,
                            "http_status": status_code,
                            "status": "not_returned_or_rate_limited",
                        }
                    )
        if args.website:
            observer = WebsiteContactObserver(
                http_client=http,
                dns_resolver=SystemDNSResolver(),
                store=store,
            )
            website_results = [
                {
                    "company_id": str(row.get("cnpj") or ""),
                    **observer.observe_company(row),
                }
                for row in rows
            ]
        company_ids = [str(row.get("cnpj") or "") for row in rows]
        report = service.build_report(company_ids)
        present_sources = set(report.get("source_ids_present", []))
        report.update(
            {
                "source_evidence_present": {
                    "receita_federal_cnpj_open_data": "receita_federal_cnpj_open_data"
                    in present_sources,
                    "cnpjws_public_api": "cnpjws_public_api" in present_sources,
                    "company_website": "company_website" in present_sources,
                },
                "input_file": Path(args.input).name,
                "input_offset": args.offset,
                "input_limit": args.limit,
                "input_sha256": hashlib.sha256(
                    Path(args.input).read_bytes()
                ).hexdigest(),
                "registry_observations_inserted": imported,
                "cnpj_snapshot_enabled": bool(args.cnpj_store),
                "cnpj_snapshot_observations_inserted": snapshot_inserted,
                "cnpj_snapshot_results": snapshot_results,
                "cnpjws_enabled": args.cnpjws,
                "cnpjws_results": provider_results,
                "website_enabled": args.website,
                "website_results": website_results,
                "contact_reachability_tested": False,
                "outbound_contact_performed": False,
                "automatic_replacement_allowed": False,
            }
        )
        Path(args.out).parent.mkdir(parents=True, exist_ok=True)
        with open(args.out, "x", encoding="utf-8") as handle:
            json.dump(report, handle, ensure_ascii=False, indent=2)
            handle.write("\n")
        if args.assessment_csv:
            _write_assessment_csv(args.assessment_csv, report)
    except (OSError, ValueError, httpx.HTTPError) as exc:
        print(f"erro: {type(exc).__name__}: {exc}", file=sys.stderr)
        return 2
    finally:
        http.close()
        store.close()
    print(
        json.dumps(
            {
                "companies_assessed": report["companies_assessed"],
                "registry_observations_inserted": imported,
                "cnpj_snapshot_enabled": bool(args.cnpj_store),
                "cnpj_snapshot_observations_inserted": snapshot_inserted,
                "cnpj_snapshot_results": snapshot_results,
                "cnpjws_enabled": args.cnpjws,
                "website_enabled": args.website,
                "status_counts": report["status_counts"],
                "report": args.out,
                "assessment_csv": args.assessment_csv,
                "automatic_replacement_allowed": False,
                "outbound_contact_performed": False,
            },
            ensure_ascii=False,
            indent=2,
        )
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
