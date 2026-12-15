#!/usr/bin/env python3
"""CLI fina da ferramenta própria de documentos do Jarvis Prospecto.

Uso (VM ou Termux, só stdlib):

    python scripts/prospecto_documents.py sample \
        --input leads.json --output amostra.pdf \
        --segment construtoras --city Florianopolis --date 14/12/2026
    python scripts/prospecto_documents.py spreadsheet \
        --input leads.csv --output amostra.xlsx
    python scripts/prospecto_documents.py offer \
        --output proposta.pdf --client "Empresa X" \
        --segment construtoras --city Florianopolis --date 14/12/2026
    python scripts/prospecto_documents.py market-report \
        --input empresas.json --output relatorio.pdf \
        --segment construtoras --city "Grande Florianopolis" \
        --competence 2026-11 --price-brl 147
    python scripts/prospecto_documents.py service-offer \
        --config oferta.json --output oferta.pdf

Entrada de leads: JSON (lista de objetos) ou CSV (``;`` ou ``,``).
Com ``--json`` imprime o resultado como objeto JSON (padrão da skill
jarvis-cli-harness), para ser chamada pelo adapter genérico de CLI.
Nenhum dado real de lead fica no repositório: entrada e saída são
arquivos do operador, fora do git.
"""

from __future__ import annotations

import argparse
import csv
import hashlib
import io
import json
import sys
from datetime import date
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from app.adapters.infrastructure.prospecting.documents import (  # noqa: E402
    OfferPricing,
    normalize_leads,
    render_market_report_pdf,
    render_offer_pdf,
    render_sample_csv,
    render_sample_pdf,
    render_sample_xlsx,
    render_service_offer_pdf,
)
from app.domain.self_funding.market_report import build_market_report  # noqa: E402


def _load_leads(path: Path) -> list[dict]:
    text = path.read_text(encoding="utf-8-sig")
    if path.suffix.lower() == ".json":
        payload = json.loads(text)
        if isinstance(payload, dict):
            payload = payload.get("leads", payload.get("rows", []))
        if not isinstance(payload, list):
            raise ValueError("JSON de leads deve ser uma lista de objetos")
        return payload
    sample = text[:2048]
    delimiter = ";" if sample.count(";") >= sample.count(",") else ","
    reader = csv.DictReader(io.StringIO(text), delimiter=delimiter)
    return [dict(row) for row in reader]


def _emit(result: dict, as_json: bool) -> None:
    if as_json:
        print(json.dumps(result, ensure_ascii=False))
    else:
        print(f"{result['path']} ({result['bytes']} bytes, sha256 {result['sha256'][:12]})")


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="command", required=True)

    sample = sub.add_parser("sample", help="PDF de amostra de leads")
    sample.add_argument("--input", required=True)
    sample.add_argument("--output", required=True)
    sample.add_argument("--segment", default="")
    sample.add_argument("--city", default="")
    sample.add_argument("--date", default=date.today().strftime("%d/%m/%Y"))
    sample.add_argument("--json", action="store_true")

    sheet = sub.add_parser("spreadsheet", help="Planilha da amostra (xlsx/csv)")
    sheet.add_argument("--input", required=True)
    sheet.add_argument("--output", required=True)
    sheet.add_argument("--json", action="store_true")

    offer = sub.add_parser("offer", help="PDF de proposta com os niveis")
    offer.add_argument("--output", required=True)
    offer.add_argument("--client", default="")
    offer.add_argument("--segment", default="")
    offer.add_argument("--city", default="")
    offer.add_argument("--date", default=date.today().strftime("%d/%m/%Y"))
    offer.add_argument("--validity-days", type=int, default=7)
    offer.add_argument("--pricing-json", default="")
    offer.add_argument("--json", action="store_true")

    market = sub.add_parser("market-report", help="PDF de relatório de mercado local")
    market.add_argument("--input", required=True, help="JSON/CSV de empresas da base")
    market.add_argument("--output", required=True)
    market.add_argument("--segment", required=True)
    market.add_argument("--city", default="")
    market.add_argument("--competence", default="")
    market.add_argument("--price-brl", type=float, default=None)
    market.add_argument("--example", action="store_true",
                        help="marca o PDF como dados de exemplo (fictícios)")
    market.add_argument("--date", default=date.today().strftime("%d/%m/%Y"))
    market.add_argument("--json", action="store_true")

    service = sub.add_parser("service-offer", help="PDF genérico de oferta de serviço")
    service.add_argument("--config", required=True, help="JSON da oferta")
    service.add_argument("--output", required=True)
    service.add_argument("--date", default=date.today().strftime("%d/%m/%Y"))
    service.add_argument("--json", action="store_true")

    args = parser.parse_args(argv)
    output = Path(args.output).expanduser()
    try:
        if args.command == "sample":
            leads = normalize_leads(_load_leads(Path(args.input)))
            content = render_sample_pdf(
                leads, segment=args.segment, city=args.city, generated_on=args.date
            )
            extra = {"leads": len(leads)}
        elif args.command == "spreadsheet":
            leads = normalize_leads(_load_leads(Path(args.input)))
            suffix = output.suffix.lower().lstrip(".")
            if suffix == "xlsx":
                content = render_sample_xlsx(leads)
            elif suffix == "csv":
                content = render_sample_csv(leads)
            else:
                raise ValueError("saida da planilha deve terminar em .xlsx ou .csv")
            extra = {"leads": len(leads)}
        elif args.command == "market-report":
            report = build_market_report(
                _load_leads(Path(args.input)),
                segment=args.segment,
                city=args.city,
                competence=args.competence,
                example=args.example,
            )
            content = render_market_report_pdf(
                report.as_dict(), generated_on=args.date,
                price_brl=args.price_brl,
            )
            extra = {"total": report.total, "example": report.example}
        elif args.command == "service-offer":
            config = json.loads(Path(args.config).read_text(encoding="utf-8"))
            if not isinstance(config, dict):
                raise ValueError("config da oferta deve ser um objeto JSON")
            allowed = {"title", "subtitle", "intro", "bullets", "price_lines",
                       "terms", "validity_days", "example", "brand"}
            unknown = sorted(set(config) - allowed)
            if unknown:
                raise ValueError(f"campos desconhecidos na oferta: {', '.join(unknown)}")
            content = render_service_offer_pdf(
                generated_on=args.date, **config
            )
            extra = {}
        else:
            pricing = (
                OfferPricing.from_mapping(json.loads(args.pricing_json))
                if args.pricing_json
                else OfferPricing()
            )
            content = render_offer_pdf(
                client_name=args.client,
                segment=args.segment,
                city=args.city,
                generated_on=args.date,
                pricing=pricing,
                validity_days=args.validity_days,
            )
            extra = {}
    except (OSError, ValueError, json.JSONDecodeError) as exc:
        print(json.dumps({"success": False, "error": str(exc)}), file=sys.stderr)
        return 2

    output.parent.mkdir(parents=True, exist_ok=True)
    output.write_bytes(content)
    _emit(
        {
            "success": True,
            "path": str(output.resolve()),
            "bytes": len(content),
            "sha256": hashlib.sha256(content).hexdigest(),
            **extra,
        },
        args.json,
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
