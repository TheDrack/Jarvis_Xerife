"""Enrich a campaign CSV from the local Receita CNPJ DuckDB; never sends messages."""

from __future__ import annotations

import argparse
import sqlite3
import sys
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent.parent
if str(REPO_ROOT) not in sys.path:
    sys.path.insert(0, str(REPO_ROOT))


def build_parser():
    parser = argparse.ArgumentParser(
        description="Add official CNPJ contacts to a campaign CSV."
    )
    parser.add_argument("--campaign-csv", required=True)
    parser.add_argument("--store", required=True, help="local CNPJ DuckDB")
    parser.add_argument(
        "--out", required=True, help="enriched CSV; input remains unchanged"
    )
    parser.add_argument("--outreach-db", help="SQLite suppression database")
    parser.add_argument(
        "--force", action="store_true", help="replace an existing output CSV"
    )
    return parser


def main(argv=None):
    from app.application.prospecting.contact_enrichment import (
        enrich_campaign_csv,
        resolve_outreach_database,
    )

    args = build_parser().parse_args(argv)
    try:
        suppression_db = resolve_outreach_database(args.outreach_db)
    except FileNotFoundError as error:
        print(f"erro: {error}", file=sys.stderr)
        return 2
    try:
        report = enrich_campaign_csv(
            args.campaign_csv,
            args.store,
            args.out,
            outreach_db=suppression_db,
            overwrite=args.force,
        )
    except (FileNotFoundError, FileExistsError, ValueError, sqlite3.Error) as error:
        print(f"erro: {error}", file=sys.stderr)
        return 2
    print(f"empresas no CSV: {report.companies}")
    print(f"empresas com estabelecimentos ativos: {report.matched_companies}")
    print(f"com telefone utilizável: {report.with_phone}")
    print(f"com e-mail utilizável: {report.with_email}")
    print(f"empresas com telefone suprimido: {report.suppressed_phone}")
    print(f"empresas com e-mail suprimido: {report.suppressed_email}")
    print(f"telefones não normalizados: {report.invalid_phones}")
    print(f"e-mails inválidos: {report.invalid_emails}")
    print(
        f"banco de não contato consultado: {'sim' if report.outreach_db_checked else 'não'}"
    )
    print(f"arquivo: {report.output_path}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
