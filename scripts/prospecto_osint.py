"""Run passive domain OSINT against an existing Jarvis Prospecto contacts CSV."""

from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

import httpx

ROOT = Path(__file__).resolve().parents[1]
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))
from app.adapters.infrastructure.prospecting.osint_evidence_store import (  # noqa: E402
    SQLiteOSINTEvidenceStore,
)  # noqa: E402
from app.adapters.infrastructure.prospecting.osint_network import (  # noqa: E402
    SystemDNSResolver,  # noqa: E402
)
from app.application.prospecting.osint_enrichment import (  # noqa: E402
    CompanyOSINTEnricher,  # noqa: E402
)


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="Passive OSINT enrichment for company domains."
    )
    parser.add_argument(
        "--input", required=True, help="enriched Prospecto contacts CSV"
    )
    parser.add_argument(
        "--out", required=True, help="new JSON run report; never overwritten"
    )
    parser.add_argument(
        "--store", required=True, help="SQLite append-only evidence database"
    )
    parser.add_argument(
        "--limit",
        type=int,
        default=20,
        help="maximum companies to process (default: 20; use a larger value explicitly)",
    )
    parser.add_argument(
        "--evidence-out", help="optional CSV export of evidence collected in this run"
    )
    return parser


def main(argv: list[str] | None = None) -> int:
    args = build_parser().parse_args(argv)
    if args.limit is not None and args.limit < 1:
        print("erro: --limit deve ser positivo", file=sys.stderr)
        return 2
    for output in (args.out, args.evidence_out):
        if output and Path(output).exists():
            print(f"erro: saída já existe: {output}", file=sys.stderr)
            return 2
    if not Path(args.input).is_file():
        print(f"erro: CSV de entrada não encontrado: {args.input}", file=sys.stderr)
        return 2
    store = SQLiteOSINTEvidenceStore(args.store)
    http_client = httpx.Client(
        timeout=8.0,
        follow_redirects=False,
        headers={
            "User-Agent": CompanyOSINTEnricher.USER_AGENT,
            "Accept": "application/json,text/html;q=0.8",
        },
    )
    try:
        enricher = CompanyOSINTEnricher(
            store=store, http_client=http_client, dns_resolver=SystemDNSResolver()
        )
        report = enricher.enrich_csv(args.input, args.out, limit=args.limit)
        if args.evidence_out:
            import csv

            with Path(args.input).open("r", encoding="utf-8-sig", newline="") as handle:
                company_ids = [row.get("cnpj", "") for row in csv.DictReader(handle)][
                    : args.limit
                ]
            store.export_csv(args.evidence_out, company_ids)
            report["evidence_csv"] = str(Path(args.evidence_out))
            Path(args.out).write_text(
                json.dumps(report, ensure_ascii=False, indent=2) + "\n",
                encoding="utf-8",
            )
    except (OSError, ValueError) as exc:
        print(f"erro: {type(exc).__name__}: {exc}", file=sys.stderr)
        return 2
    finally:
        http_client.close()
        store.close()
    print(
        json.dumps(
            {
                "companies_processed": report["companies_processed"],
                "companies_with_domains": report["companies_with_domains"],
                "evidence_inserted": report["evidence_inserted"],
                "report": str(Path(args.out)),
                "store": str(Path(args.store)),
                "outbound_contact_performed": False,
                "evidence_csv": report.get("evidence_csv"),
            },
            ensure_ascii=False,
            indent=2,
        )
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
