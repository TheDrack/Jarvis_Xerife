"""Selection guards for the objective namespace (ADR-006 R1).

Blocked/complete objectives never enter an automatic queue, explicit
selection fails closed on unmet dependencies, and legacy bare CAP-###
input is normalized instead of rejected or silently mismatched.
"""

import sys

import pytest

from scripts import evolve_all_pending

EVIDENCE = {
    "command": "pytest -q",
    "result": "passed",
    "recorded_at": "2026-12-13T10:00:00Z",
}


def _objectives():
    return [
        {
            "id": "objective:CAP-001",
            "title": "Completed prerequisite",
            "status": "complete",
            "depends_on": [],
            "evidence": EVIDENCE,
        },
        {
            "id": "objective:CAP-002",
            "title": "Blocked despite completed dependencies",
            "status": "blocked",
            "depends_on": ["objective:CAP-001"],
            "priority": 1,
        },
        {
            "id": "objective:CAP-003",
            "title": "Pending objective",
            "status": "pending",
            "depends_on": [],
            "priority": 5,
        },
        {
            "id": "objective:CAP-004",
            "title": "Unverified historical claim",
            "status": "unverified",
            "claimed_status": "complete",
            "depends_on": ["objective:CAP-001"],
            "priority": 10,
        },
        {
            "id": "objective:CAP-005",
            "title": "Pending objective with blocked dependency",
            "status": "pending",
            "depends_on": ["objective:CAP-002"],
            "priority": 1,
        },
    ]


def test_batch_selection_excludes_blocked_and_complete_objectives():
    caps = _objectives()
    completed = {c["id"] for c in caps if c["status"] == "complete"}
    ordered = evolve_all_pending._topological_sort(caps, completed)
    ids = [c["id"] for c in ordered]
    assert "objective:CAP-002" not in ids  # blocked never queues
    assert "objective:CAP-001" not in ids  # complete is terminal
    # Fail closed: CAP-005 depends on a blocked objective, not queued.
    assert "objective:CAP-005" not in ids
    assert ids == ["objective:CAP-003", "objective:CAP-004"]


def _run_main(monkeypatch, argv):
    monkeypatch.setattr(
        evolve_all_pending, "_load_capabilities", lambda: _objectives()
    )
    monkeypatch.setattr(sys, "argv", argv)
    with pytest.raises(SystemExit) as excinfo:
        evolve_all_pending.main()
    return excinfo.value.code


def test_explicit_batch_selection_rejects_blocked_objective(monkeypatch):
    code = _run_main(
        monkeypatch,
        ["evolve_all_pending.py", "--dry-run", "--cap-id", "objective:CAP-002"],
    )
    assert code == 1


def test_explicit_batch_selection_rejects_uncompleted_dependencies(monkeypatch):
    code = _run_main(
        monkeypatch,
        ["evolve_all_pending.py", "--dry-run", "--cap-id", "objective:CAP-005"],
    )
    assert code == 1


def test_explicit_batch_selection_accepts_legacy_id(monkeypatch, capsys):
    code = _run_main(
        monkeypatch, ["evolve_all_pending.py", "--dry-run", "--cap-id", "CAP-003"]
    )
    assert code == 0
    assert "objective:CAP-003" in capsys.readouterr().out


def test_auto_evolution_normalizes_legacy_cap_id(monkeypatch):
    from app.application.services.auto_evolutionV2 import AutoEvolutionServiceV2

    class FakeSelector:
        hold_reason = "none"

        def find_next_mission(self):
            return {
                "legacy_capability_id": "objective:CAP-029",
                "title": "World Model",
                "objective": "obj",
                "expected_result": "exp",
                "status": "ready",
                "priority": 1,
                "depends_on": [],
                "criterion_id": "C1-WORLD-MODEL",
                "target_file": "app/x.py",
                "tests": [],
                "risk": "low",
                "roadmap_context": "ctx",
            }

    service = AutoEvolutionServiceV2(mission_selector=FakeSelector())
    monkeypatch.setenv("EVOLUTION_ENABLED", "true")
    monkeypatch.setattr(
        service,
        "_evolve_capability",
        lambda cap_id, mission, ctx, attempts, mission_id=None: {
            "success": True,
            "cap_id": cap_id,
        },
    )

    legacy = service.execute({"action": "evolve_cap", "cap_id": "CAP-029"})
    assert legacy == {"success": True, "cap_id": "objective:CAP-029"}

    wrong_namespace = service.execute(
        {"action": "evolve_cap", "cap_id": "capability:memory"}
    )
    assert wrong_namespace["success"] is False
    assert wrong_namespace["reason"] == "requested_capability_id_invalid"
