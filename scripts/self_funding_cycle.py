#!/usr/bin/env python3
"""Self-funding loop CLI: research cycle, report and accounting.

Data lives outside the repository (default
``~/.local/share/jarvis/self-funding/store.jsonl``, override with
``JARVIS_SELF_FUNDING_STORE`` or ``--store``). This CLI never spends,
never creates accounts and never dispatches messages; gate-blocked
ideas are recorded as proposals for the user.
"""
from __future__ import annotations

import argparse
import json
import os
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))

from app.domain.self_funding import (  # noqa: E402
    CatalogResearchSource,
    SelfFundingStore,
    accounting,
    health,
    record_ledger,
    record_metrics,
    render_report,
    run_cycle,
)

DEFAULT_CATALOG = ROOT / "config" / "self_funding" / "research_catalog.json"


def _store(args: argparse.Namespace) -> SelfFundingStore:
    path = (
        args.store
        or os.environ.get("JARVIS_SELF_FUNDING_STORE")
        or str(Path.home() / ".local" / "share" / "jarvis" / "self-funding" / "store.jsonl")
    )
    return SelfFundingStore(Path(path))


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--store", default=None, help="path to the JSONL store (data, outside the repo)")
    sub = parser.add_subparsers(dest="command", required=True)

    cycle = sub.add_parser("cycle", help="run one research/evaluation cycle")
    cycle.add_argument("--catalog", default=str(DEFAULT_CATALOG))
    cycle.add_argument("--max-ideas", type=int, default=5)

    sub.add_parser("report", help="print the readable self-funding report")
    sub.add_parser("health", help="print loop health as JSON")
    sub.add_parser("accounting", help="print accounting as JSON")

    ledger = sub.add_parser("ledger", help="record revenue/cost/avoided cost")
    ledger.add_argument("kind", choices=["receita", "custo", "custo_evitado"])
    ledger.add_argument("amount_brl", type=float)
    ledger.add_argument("description")
    ledger.add_argument("--experiment", default=None)

    metrics = sub.add_parser("metrics", help="record experiment metrics")
    metrics.add_argument("experiment_id")
    metrics.add_argument("pairs", nargs="+", help="key=value numeric pairs")
    metrics.add_argument("--status", default=None)

    args = parser.parse_args(argv)
    store = _store(args)

    if args.command == "cycle":
        source = CatalogResearchSource(Path(args.catalog))
        result = run_cycle(store, source, topics=source.topics(),
                           max_ideas=args.max_ideas)
        print(json.dumps(result, ensure_ascii=False, indent=2))
    elif args.command == "report":
        print(render_report(store), end="")
    elif args.command == "health":
        print(json.dumps(health(store), ensure_ascii=False, indent=2))
    elif args.command == "accounting":
        print(json.dumps(accounting(store), ensure_ascii=False, indent=2))
    elif args.command == "ledger":
        entry = record_ledger(store, args.kind, args.amount_brl,
                              args.description, experiment_id=args.experiment)
        print(json.dumps(entry.__dict__, ensure_ascii=False, indent=2))
    elif args.command == "metrics":
        pairs = {}
        for pair in args.pairs:
            key, _, value = pair.partition("=")
            pairs[key] = float(value)
        record_metrics(store, args.experiment_id, pairs, status=args.status)
        print(json.dumps({"experiment_id": args.experiment_id, "metrics": pairs},
                         ensure_ascii=False, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
