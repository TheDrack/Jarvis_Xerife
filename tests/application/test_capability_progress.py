"""Internal CAP roadmap loop: progress, eligible missions, verification queue."""
import json
from pathlib import Path

from app.application.services.capability_progress import (
    eligible_missions,
    scan_evidence_ids,
    summarize,
    verification_queue,
)

ROOT = Path(__file__).resolve().parents[2]


def _cap(number, status, **overrides):
    cap = {
        "id": f"objective:CAP-{number:03d}",
        "title": f"Capability {number}",
        "description": "",
        "status": status,
        "priority": 5,
        "depends_on": [],
        "auto": True,
    }
    cap.update(overrides)
    return cap


def test_summarize_counts_by_status():
    caps = [_cap(1, "unverified", claimed_status="complete"), _cap(2, "pending"),
            _cap(3, "partial"), _cap(4, "complete")]
    assert summarize(caps) == {
        "total": 4, "complete": 1, "unverified": 1, "partial": 1,
        "pending": 1, "blocked": 0,
    }


def test_blocked_mission_does_not_stall_the_list():
    caps = [
        _cap(29, "pending", priority=1),
        _cap(58, "pending", priority=5, depends_on=["objective:CAP-055"]),
        _cap(55, "unverified", claimed_status="complete"),
        _cap(60, "partial", priority=5, depends_on=["objective:CAP-058"]),
        _cap(75, "pending", priority=7, title="Create value-generating activities",
             description="generate recurring revenue"),
    ]
    missions = eligible_missions(caps, blocked_ids=["objective:CAP-029"])
    ids = [m["capability_id"] for m in missions]
    assert "objective:CAP-029" not in ids  # blocked stays blocked
    assert "objective:CAP-058" in ids  # dependency claimed-complete satisfies
    assert "objective:CAP-060" not in ids  # dependency still pending
    revenue = next(m for m in missions if m["capability_id"] == "objective:CAP-075")
    assert revenue["requires_user_gate"] is True
    assert revenue["acceptance_criteria"]


def test_verification_queue_weakest_evidence_first():
    caps = [
        _cap(1, "unverified", claimed_status="complete", priority=1),
        _cap(2, "unverified", claimed_status="complete", priority=1),
        _cap(3, "pending"),
    ]
    queue = verification_queue(
        caps, module_ids={"objective:CAP-001", "objective:CAP-002"},
        tested_ids={"objective:CAP-001"},
    )
    assert [q["capability_id"] for q in queue] == ["objective:CAP-002", "objective:CAP-001"]


def test_scan_evidence_ids():
    assert scan_evidence_ids(["test CAP-001 and objective:CAP-102"]) == {
        "objective:CAP-001", "objective:CAP-102",
    }


def test_real_catalog_produces_eligible_missions():
    catalog = json.loads((ROOT / "data" / "capabilities.json").read_text(encoding="utf-8"))
    caps = catalog["capabilities"]
    progress = summarize(caps)
    assert progress["total"] == 102
    missions = eligible_missions(caps, blocked_ids=["objective:CAP-029"])
    assert missions, "loop interno não pode ficar idle com pending elegível"
    assert all(m["capability_id"] != "objective:CAP-029" for m in missions)
