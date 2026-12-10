"""C1-ADR004-REFERENCE-HASH-01 acceptance tests.

One semantic observation hash, shared by the ADR-004 history adapters and
the World Model; exact reads by natural key; World Model snapshot records
that reference the ADR-004 row instead of duplicating its payload.
"""

import json
from datetime import datetime, timedelta, timezone
from hashlib import sha256

import pytest
from pydantic import ValidationError

from app.adapters.infrastructure.intelligence.supabase_intelligence_history import (
    SupabaseIntelligenceHistoryAdapter as WorkerHistoryAdapter,
)
from app.domain.intelligence.contracts import (
    IntelligenceEvidence,
    IntelligenceObservation,
    SourceObservationReference,
    semantic_observation_hash,
)
from app.domain.intelligence.source_scope_policy import (
    ScopeClass,
    ScopeDecisionReason,
    ScopeDecisionStatus,
    ScopeReference,
    SourceScopeDecision,
    VisibilityClass,
)
from app.domain.intelligence.world_model import WorldModelProjector
from app.domain.intelligence.world_model_repository import (
    WorldModelProjectionRecord,
    WorldModelSnapshotRecord,
    WorldModelSnapshotView,
    WorldModelWrite,
    canonical_observation_hash,
)

NOW = datetime(2026, 12, 6, 17, 0, tzinfo=timezone.utc)
SHARED_NAMESPACE = "urn:jarvis:public:aircraft"


def observation(*, source_id="radar-a", entity_id="aircraft-01", observed_at=NOW):
    return IntelligenceObservation(
        observation_id=f"{source_id}:{entity_id}",
        source_id=source_id,
        entity_type="aircraft",
        entity_id=entity_id,
        observed_at=observed_at,
        attributes={"speed_mps": 120.5, "grounded": False},
        evidence=(
            IntelligenceEvidence(
                source_id=source_id,
                source_name="Radar A",
                url="https://radar.example/aircraft/01",
                collected_at=observed_at,
                license_or_terms="fixture",
            ),
        ),
    )


def decision(
    *,
    source_id="radar-a",
    scope_class=ScopeClass.USER,
    scope_id="user_opaque_01",
    namespaces=(),
    policy_version="v1",
):
    is_global = scope_class is ScopeClass.GLOBAL
    return SourceScopeDecision(
        status=ScopeDecisionStatus.AUTHORIZED,
        reason=ScopeDecisionReason.CLASSIFIED,
        source_id=source_id,
        scope=ScopeReference(scope_class=scope_class, scope_id=scope_id),
        visibility=VisibilityClass.PUBLIC if is_global else VisibilityClass.PRIVATE,
        projection_allowed=True,
        shared_identity_namespaces=frozenset(namespaces),
        retention_policy_id="retention-90d",
        sensitivity_class="public" if is_global else "personal",
        policy_id="jarvis.source-scope",
        policy_version=policy_version,
        public_read_only_reference_allowed=is_global,
    )


def write_for(*, snapshot=None, scope_decision=None):
    snapshot = snapshot or observation()
    scope_decision = scope_decision or decision()
    projector = WorldModelProjector(
        projector_id="world-model",
        projector_version="v1",
        shared_identity_namespaces=scope_decision.shared_identity_namespaces,
    )
    projected = projector.project(
        snapshot,
        scope_id=scope_decision.scope.scope_id,
        snapshot_content_hash=canonical_observation_hash(snapshot),
    )
    return WorldModelWrite(
        source_snapshot=snapshot,
        projection=projected,
        scope_decision=scope_decision,
    )


def test_semantic_hash_is_the_adr004_history_content_hash():
    """The World Model hash and the ADR-004 history hash are the same value."""
    snapshot = observation()

    history_hash = WorkerHistoryAdapter._observation_row(snapshot)["content_hash"]

    assert semantic_observation_hash(snapshot) == history_hash
    assert canonical_observation_hash(snapshot) == history_hash


def test_semantic_hash_preserves_observed_at_and_excludes_collected_at():
    first = observation(observed_at=NOW)
    later = observation(observed_at=NOW + timedelta(minutes=5))
    recollected = first.model_copy(
        update={
            "evidence": (
                first.evidence[0].model_copy(
                    update={"collected_at": NOW + timedelta(minutes=8)}
                ),
            )
        }
    )

    assert semantic_observation_hash(first) != semantic_observation_hash(later)
    assert semantic_observation_hash(first) == semantic_observation_hash(recollected)


def test_semantic_hash_changes_when_semantic_content_changes():
    first = observation()
    changed = first.model_copy(
        update={"attributes": {"speed_mps": 121.0, "grounded": False}}
    )

    assert semantic_observation_hash(first) != semantic_observation_hash(changed)


def test_reference_is_the_adr004_natural_key():
    snapshot = observation()

    reference = SourceObservationReference.from_observation(snapshot)

    assert reference.source_id == snapshot.source_id
    assert reference.entity_type == snapshot.entity_type
    assert reference.entity_id == snapshot.entity_id
    assert reference.observed_at == snapshot.observed_at.astimezone(timezone.utc)
    assert reference.content_hash == semantic_observation_hash(snapshot)


def test_reference_normalizes_observed_at_to_utc():
    observed = datetime(2026, 12, 6, 18, 0, tzinfo=timezone(timedelta(hours=1)))
    snapshot = observation(observed_at=observed)

    reference = SourceObservationReference.from_observation(snapshot)

    assert reference.observed_at == datetime(2026, 12, 6, 17, 0, tzinfo=timezone.utc)


def test_reference_rejects_naive_observed_at_and_bad_content_hash():
    with pytest.raises(ValidationError, match="timezone-aware"):
        SourceObservationReference(
            source_id="radar-a",
            entity_type="aircraft",
            entity_id="aircraft-01",
            observed_at=datetime(2026, 12, 6, 17, 0),
            content_hash="0" * 64,
        )
    with pytest.raises(ValidationError):
        SourceObservationReference(
            source_id="radar-a",
            entity_type="aircraft",
            entity_id="aircraft-01",
            observed_at=NOW,
            content_hash="not-a-sha256-digest",
        )


def test_snapshot_record_stores_a_reference_and_no_raw_payload():
    write = write_for()
    record = WorldModelSnapshotRecord.from_write(
        write, record_id="snapshot-01", recorded_at=NOW
    )

    assert "source_snapshot" not in type(record).model_fields
    assert "source_reference" in type(record).model_fields
    assert record.source_reference == SourceObservationReference.from_observation(
        write.source_snapshot
    )
    assert record.content_hash == record.source_reference.content_hash
    dumped = json.dumps(record.model_dump(mode="json"))
    assert "source_snapshot" not in dumped
    assert "speed_mps" not in dumped
    assert "grounded" not in dumped


def test_snapshot_record_is_immutable():
    write = write_for()
    record = WorldModelSnapshotRecord.from_write(
        write, record_id="snapshot-01", recorded_at=NOW
    )

    with pytest.raises(ValidationError):
        record.record_id = "snapshot-02"


def test_snapshot_record_rejects_reference_content_hash_mismatch():
    write = write_for()
    reference = SourceObservationReference.from_observation(write.source_snapshot)
    tampered = reference.model_copy(
        update={"content_hash": sha256(b"unrelated").hexdigest()}
    )

    with pytest.raises(ValidationError, match="does not match source reference"):
        WorldModelSnapshotRecord(
            record_id="snapshot-01",
            scope=write.scope,
            source_reference=tampered,
            scope_decision=write.scope_decision,
            idempotency_key=write.idempotency_key,
            content_hash=write.source_snapshot_hash,
            recorded_at=NOW,
            record_version=1,
        )


def test_snapshot_record_rejects_scope_or_source_decision_mismatch():
    write = write_for()
    reference = SourceObservationReference.from_observation(write.source_snapshot)

    with pytest.raises(ValidationError, match="authorized source scope"):
        WorldModelSnapshotRecord(
            record_id="snapshot-01",
            scope=ScopeReference(scope_class=ScopeClass.USER, scope_id="other_scope"),
            source_reference=reference,
            scope_decision=write.scope_decision,
            idempotency_key=write.idempotency_key,
            content_hash=write.source_snapshot_hash,
            recorded_at=NOW,
            record_version=1,
        )


def test_replaying_the_same_write_rebuilds_the_identical_snapshot_record():
    write = write_for()
    first = WorldModelSnapshotRecord.from_write(
        write, record_id="snapshot-01", recorded_at=NOW
    )
    second = WorldModelSnapshotRecord.from_write(
        write, record_id="snapshot-01", recorded_at=NOW
    )

    assert first == second
    assert first.idempotency_key == second.idempotency_key
    assert first.content_hash == second.content_hash
    assert first.source_reference == second.source_reference


def test_snapshot_view_validates_projection_against_the_reference():
    write = write_for()
    record = WorldModelSnapshotRecord.from_write(
        write, record_id="snapshot-01", recorded_at=NOW
    )
    active = WorldModelProjectionRecord(
        record_id="projection-01",
        snapshot_record_id=record.record_id,
        scope_decision=write.scope_decision,
        projection=write.projection,
        recorded_at=NOW,
        record_version=1,
    )
    view = WorldModelSnapshotView(snapshot=record, active_projection=active)

    assert view.snapshot.source_reference.entity_id == "aircraft-01"
    assert view.snapshot.source_reference.content_hash == write.source_snapshot_hash
    assert view.active_projection.projection.snapshot_content_hash == (
        write.source_snapshot_hash
    )
