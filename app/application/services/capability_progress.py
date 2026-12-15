"""Internal roadmap loop: advance the CAP capability list on its own.

Companion to external_discovery.  The catalog (data/capabilities.json,
objective:CAP-001..102) is the Marvel-Jarvis capability list the project
must eventually cover.  Historically the evolution selector idled because
roadmap_missions.json held a single blocked/high mission.  This module
makes progress measurable and generates eligible missions from
pending/partial entries without letting one blocked mission stall the list:

- summarize(): counts by status (progress over time is recorded by caller);
- eligible_missions(): pending/partial whose dependencies are satisfied,
  ordered by priority, excluding blocked ones and flagging entries that
  need a user gate (money, credentials, DDL, schema) as proposals;
- verification_queue(): unverified (claimed complete, no execution
  evidence) entries ordered for evidence checking, with the evidence
  signals found in the repo (capability module, test reference).

It never reclassifies anything by itself: status changes still require
recorded evidence {command, result: passed, recorded_at} per ADR-006.
"""
from __future__ import annotations

import re
from typing import Any, Iterable

_GATE_TERMS = (
    "revenue", "economic", "reinvest", "creator", "sustain itself",
    "sustain own", "profitable", "return on", "credential", "payment",
)


def _satisfied(cap: dict[str, Any]) -> bool:
    return cap.get("status") == "complete" or cap.get("claimed_status") == "complete"


def summarize(capabilities: Iterable[dict[str, Any]]) -> dict[str, int]:
    counts = {"total": 0, "complete": 0, "unverified": 0, "partial": 0, "pending": 0, "blocked": 0}
    for cap in capabilities:
        counts["total"] += 1
        status = str(cap.get("status") or "pending")
        counts[status if status in counts else "pending"] += 1
    return counts


def eligible_missions(
    capabilities: list[dict[str, Any]],
    *,
    blocked_ids: Iterable[str] = (),
    limit: int = 5,
) -> list[dict[str, Any]]:
    by_id = {cap["id"]: cap for cap in capabilities}
    blocked = set(blocked_ids)
    missions: list[dict[str, Any]] = []
    candidates = [
        cap
        for cap in capabilities
        if cap.get("status") in {"pending", "partial"}
        and cap["id"] not in blocked
        and cap.get("auto", True)
        and all(
            dep in by_id and _satisfied(by_id[dep]) for dep in cap.get("depends_on", [])
        )
    ]
    candidates.sort(key=lambda c: (int(c.get("priority") or 99), c["id"]))
    for cap in candidates[:limit]:
        haystack = f"{cap.get('title', '')} {cap.get('description', '')}".lower()
        requires_gate = any(term in haystack for term in _GATE_TERMS)
        missions.append(
            {
                "capability_id": cap["id"],
                "title": cap.get("title", ""),
                "status": cap.get("status"),
                "priority": cap.get("priority"),
                "depends_on": list(cap.get("depends_on", [])),
                "requires_user_gate": requires_gate,
                "acceptance_criteria": [
                    "Implementação em branch própria com testes que provem o comportamento",
                    "CI verde nos 3 checks pytest + revisão adversarial do diff",
                    "Evidência registrada {command, result: passed, recorded_at} antes de marcar complete",
                ],
            }
        )
    return missions


def verification_queue(
    capabilities: list[dict[str, Any]],
    *,
    module_ids: Iterable[str] = (),
    tested_ids: Iterable[str] = (),
    limit: int = 5,
) -> list[dict[str, Any]]:
    """Unverified claims ordered for evidence checking (weakest evidence first)."""
    modules, tested = set(module_ids), set(tested_ids)
    queue = []
    for cap in capabilities:
        if cap.get("status") != "unverified":
            continue
        queue.append(
            {
                "capability_id": cap["id"],
                "title": cap.get("title", ""),
                "priority": cap.get("priority"),
                "has_module": cap["id"] in modules,
                "has_test_reference": cap["id"] in tested,
            }
        )
    queue.sort(
        key=lambda item: (
            item["has_test_reference"],
            item["has_module"],
            int(item["priority"] or 99),
            item["capability_id"],
        )
    )
    return queue[:limit]


_CAP_REF = re.compile(r"CAP-(\d{3})")


def scan_evidence_ids(texts: Iterable[str]) -> set[str]:
    """Extract objective:CAP-### ids referenced by given file contents."""
    found: set[str] = set()
    for text in texts:
        for number in _CAP_REF.findall(text):
            found.add(f"objective:CAP-{number}")
    return found
