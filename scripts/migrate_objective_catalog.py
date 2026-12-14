#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Migrate data/capabilities.json to the objective: namespace (ADR-006 R1).

Idempotent: running it on an already-migrated catalog changes nothing.
Use --check to fail (exit 1) when the file on disk is not migrated yet,
without writing.
"""

from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

_ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(_ROOT))

from app.domain.capabilities.objectives import migrate_catalog  # noqa: E402


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--path",
        default=str(_ROOT / "data" / "capabilities.json"),
        help="Objective catalog to migrate (default: data/capabilities.json)",
    )
    parser.add_argument(
        "--check",
        action="store_true",
        help="Only verify the catalog is migrated; do not write",
    )
    args = parser.parse_args()

    path = Path(args.path)
    payload = json.loads(path.read_text(encoding="utf-8"))
    migrated = migrate_catalog(payload)

    if migrated == payload:
        print(f"✅ {path} já está no namespace objective: (nada a fazer)")
        return 0
    if args.check:
        print(f"❌ {path} ainda não foi migrado para o namespace objective:")
        return 1

    path.write_text(
        json.dumps(migrated, ensure_ascii=False, indent=2) + "\n",
        encoding="utf-8",
    )
    unverified = sum(
        1 for entry in migrated["capabilities"] if entry["status"] == "unverified"
    )
    print(
        f"✅ {path} migrado: {len(migrated['capabilities'])} objectives, "
        f"{unverified} unverified (claim heurístico preservado)"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
