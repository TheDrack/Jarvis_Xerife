#!/usr/bin/env python3
"""Print today's Prospecto follow-up queue (D1/D3/D7), owners first.

Reads the operational contact registry (JSON list of ContactRecord, kept
outside the repo) and prints who is due, with a ready draft. It never
sends anything and never writes state: the operator sends from their own
WhatsApp and records the outcome in the registry (``followups_sent``,
``opt_out``, ``negative_reply``, ``closed``).

Follow-ups are not new contacts: they do not consume the daily budget of
10 new confirmed-WhatsApp contacts. Run it in the morning seller routine,
before preparing the day's new contacts:

    python scripts/prospecto_followup.py --registry ~/seller-contacts.json
    python scripts/prospecto_followup.py --registry ~/seller-contacts.json --json
"""

from __future__ import annotations

import argparse
import json
import sys
from datetime import date
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))

from app.application.prospecting.followup import (  # noqa: E402
    ContactRecord,
    due_followups,
)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--registry", required=True, help="JSON list of contact records (outside the repo)")
    parser.add_argument("--today", help="ISO date override (default: today)")
    parser.add_argument("--json", action="store_true", help="machine-readable output")
    args = parser.parse_args(argv)

    raw = json.loads(Path(args.registry).expanduser().read_text(encoding="utf-8"))
    records = [ContactRecord.model_validate(item) for item in raw]
    today = date.fromisoformat(args.today) if args.today else date.today()
    queue = due_followups(records, today=today)

    if args.json:
        print(json.dumps([item.model_dump(mode="json") for item in queue], ensure_ascii=False, indent=2))
        return 0
    if not queue:
        print(f"Nenhum follow-up devido em {today.isoformat()}.")
        return 0
    print(f"Follow-ups devidos em {today.isoformat()} ({len(queue)}; não contam no teto de 10 novos/dia):")
    for item in queue:
        overdue = f", {item.days_overdue}d de atraso" if item.days_overdue else ""
        print(f"\n[{item.stage}] {item.company} — {item.destination} "
              f"({item.decisor_class.value}{overdue})")
        print(item.draft_message)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
