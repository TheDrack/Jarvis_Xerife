"""Objective namespace catalog contract (ADR-006 R1, slice 1 of PR #876)."""

import copy
import json
from pathlib import Path

import pytest

from app.domain.capabilities.objectives import (
    ObjectiveCatalogError,
    is_objective_id,
    migrate_catalog,
    normalize_objective_id,
    validate_catalog,
)

ROOT = Path(__file__).resolve().parents[2]
EVIDENCE = {
    "command": "pytest -q",
    "result": "passed",
    "recorded_at": "2026-12-13T10:00:00Z",
}


def _real_catalog():
    return json.loads((ROOT / "data" / "capabilities.json").read_text(encoding="utf-8"))


def test_real_catalog_uses_the_objective_namespace_end_to_end():
    payload = _real_catalog()
    assert payload["schema_version"] == 2
    assert payload["namespace"] == "objective:"
    validated = validate_catalog(payload)
    assert len(validated) == len(payload["capabilities"]) == 102
    assert all(is_objective_id(entry["id"]) for entry in payload["capabilities"])
    assert all(
        is_objective_id(dep)
        for entry in payload["capabilities"]
        for dep in entry["depends_on"]
    )


def test_real_catalog_has_no_completion_claim_without_execution_evidence():
    payload = _real_catalog()
    for entry in payload["capabilities"]:
        if entry["status"] == "complete":
            assert entry["evidence"]["result"] == "passed"
    unverified = [e for e in payload["capabilities"] if e["status"] == "unverified"]
    # The 68 heuristic "complete" labels became honest unverified claims.
    assert len(unverified) == 68
    assert all(e["claimed_status"] == "complete" for e in unverified)


def test_normalize_objective_id_accepts_the_legacy_form():
    assert normalize_objective_id("CAP-042") == "objective:CAP-042"
    assert normalize_objective_id("objective:CAP-042") == "objective:CAP-042"
    assert normalize_objective_id("  CAP-042  ") == "objective:CAP-042"


@pytest.mark.parametrize(
    "value",
    ["capability:memory", "CAP-42", "CAP-0042", "objective:memory", "", "  ", None, 42],
)
def test_normalize_objective_id_refuses_other_namespaces_and_shapes(value):
    with pytest.raises(ObjectiveCatalogError):
        normalize_objective_id(value)


def test_complete_objective_requires_passing_execution_evidence():
    base = {"id": "objective:CAP-001", "status": "complete", "depends_on": []}
    with pytest.raises(ObjectiveCatalogError):
        validate_catalog({"capabilities": [base]})
    with pytest.raises(ObjectiveCatalogError):
        validate_catalog(
            {"capabilities": [{**base, "evidence": {**EVIDENCE, "result": "failed"}}]}
        )
    validated = validate_catalog({"capabilities": [{**base, "evidence": EVIDENCE}]})
    assert validated[0]["evidence"] == EVIDENCE


@pytest.mark.parametrize(
    "entry",
    [
        {"id": "CAP-001", "status": "pending", "depends_on": []},
        {"id": "objective:CAP-001", "status": "done", "depends_on": []},
        {"id": "objective:CAP-001", "status": "pending", "depends_on": ["CAP-002"]},
        {
            "id": "objective:CAP-001",
            "status": "unverified",
            "claimed_status": "unverified",
            "depends_on": [],
        },
        {"id": "objective:CAP-001", "status": "pending", "depends_on": ["objective:CAP-001"]},
        {"id": "objective:CAP-001", "status": "pending", "depends_on": ["objective:CAP-999"]},
    ],
)
def test_catalog_rejects_invalid_objectives(entry):
    with pytest.raises(ObjectiveCatalogError):
        validate_catalog({"capabilities": [entry]})


def test_migrate_catalog_is_idempotent_and_preserves_history():
    legacy = {
        "capabilities": [
            {
                "id": "CAP-001",
                "title": "Heuristic",
                "status": "complete",
                "depends_on": [],
            },
            {
                "id": "CAP-002",
                "title": "Proven",
                "status": "complete",
                "depends_on": ["CAP-001"],
                "evidence": EVIDENCE,
            },
            {"id": "CAP-003", "title": "Todo", "status": "pending", "depends_on": ["CAP-002"]},
        ]
    }
    original = copy.deepcopy(legacy)
    migrated = migrate_catalog(legacy)
    assert legacy == original  # input untouched
    assert migrate_catalog(migrated) == migrated  # idempotent

    by_id = {entry["id"]: entry for entry in migrated["capabilities"]}
    assert by_id["objective:CAP-001"]["status"] == "unverified"
    assert by_id["objective:CAP-001"]["claimed_status"] == "complete"
    assert by_id["objective:CAP-002"]["status"] == "complete"
    assert by_id["objective:CAP-002"]["evidence"] == EVIDENCE
    assert by_id["objective:CAP-003"]["depends_on"] == ["objective:CAP-002"]


def test_migrate_real_catalog_is_a_noop():
    payload = _real_catalog()
    assert migrate_catalog(payload) == payload


def test_roadmap_manifest_uses_canonical_objective_id_without_reclassifying_c1():
    manifest = json.loads(
        (ROOT / "data" / "roadmap_missions.json").read_text(encoding="utf-8")
    )
    (mission,) = manifest["missions"]
    assert mission["criterion_id"] == "C1-WORLD-MODEL"
    assert mission["legacy_capability_id"] == "objective:CAP-029"
    # R1 renames the identifier only; C1 closed verified em 2026-12-26.
    assert mission["status"] == "complete"
    assert mission["risk"] == "high"
