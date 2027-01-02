"""Generate an auditable, non-authorizing human-review sample from a campaign CSV."""
from __future__ import annotations

import argparse
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))
from app.application.prospecting.review_sample import (  # noqa: E402
    generate_review_sample,  # noqa: E402
)


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--campaign-csv", required=True)
    parser.add_argument("--out", required=True, help="review CSV")
    parser.add_argument("--manifest", required=True, help="review JSON audit manifest")
    parser.add_argument("--sample-size", type=int, default=20)
    parser.add_argument("--per-city", type=int, default=5)
    args = parser.parse_args(argv)
    try:
        report = generate_review_sample(
            args.campaign_csv, args.out, args.manifest,
            sample_size=args.sample_size, per_city=args.per_city,
        )
    except (OSError, ValueError) as error:
        print(f"erro: {error}", file=sys.stderr)
        return 2
    print(f"empresas selecionadas: {report.selected_rows}")
    print(f"distribuição por município: {report.cities}")
    print(f"setores distintos: {report.distinct_sectors}")
    print(f"com telefone: {report.with_phone}")
    print(f"com e-mail: {report.with_email}")
    print("contato autorizado: não")
    print(f"CSV: {report.output_csv}")
    print(f"manifesto: {report.manifest_json}")
    return 0

if __name__ == "__main__":
    raise SystemExit(main())
