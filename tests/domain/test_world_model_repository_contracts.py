from datetime import datetime, timedelta, timezone
from hashlib import sha256

import pytest
from pydantic import ValidationError

from app.application.ports.world_model_repository import WorldModelRepository
from app.domain.intelligence.contracts import IntelligenceEvidence, IntelligenceObservation
from app.domain.intelligence.source_scope_policy import (
    ScopeClass,
    ScopeDecisionReason,
    ScopeDecisionStatus,
    ScopeReference,
    SourceScopeDecision,
    VisibilityClass,
)
from app.domain.intelligence.world_model import CanonicalIdentityClaim, WorldModelProjector
from app.domain.intelligence.world_model_repository import (
    WorldModelPersistResult,
    WorldModelPersistStatus,
    WorldModelPromotionCommand,
    WorldModelPromotionResult,
    WorldModelPromotionStatus,
    WorldModelProjectionRecord,
    WorldModelSnapshotCursor,
    WorldModelSnapshotPage,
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
    projection_allowed=True,
):
    is_global = scope_class is ScopeClass.GLOBAL
    return SourceScopeDecision(
        status=ScopeDecisionStatus.AUTHORIZED,
        reason=(
            ScopeDecisionReason.CLASSIFIED
            if projection_allowed
            else ScopeDecisionReason.PROJECTION_DISABLED
        ),
        source_id=source_id,
        scope=ScopeReference(scope_class=scope_class, scope_id=scope_id),
        visibility=VisibilityClass.PUBLIC if is_global else VisibilityClass.PRIVATE,
        projection_allowed=projection_allowed,
        shared_identity_namespaces=frozenset(namespaces) if projection_allowed else frozenset(),
        retention_policy_id="retention-90d",
        sensitivity_class="public" if is_global else "personal",
        policy_id="jarvis.source-scope",
        policy_version="v1",
        public_read_only_reference_allowed=is_global,
    )


def projection(
    snapshot,
    scope_decision,
    *,
    projector_version="v1",
    identity_claim=None,
    scope_id=None,
    snapshot_hash=None,
    projector_namespaces=None,
):
    namespaces = (
        frozenset(projector_namespaces)
        if projector_namespaces is not None
        else scope_decision.shared_identity_namespaces
    )
    projector = WorldModelProjector(
        projector_id="world-model",
        projector_version=projector_version,
        shared_identity_namespaces=namespaces,
    )
    return projector.project(
        snapshot,
        scope_id=scope_id or scope_decision.scope.scope_id,
        snapshot_content_hash=snapshot_hash or canonical_observation_hash(snapshot),
        identity_claim=identity_claim,
    )


def write_for(*, snapshot=None, scope_decision=None, projection_override=None):
    snapshot = snapshot or observation()
    scope_decision = scope_decision or decision()
    projected = projection_override or projection(snapshot, scope_decision)
    return WorldModelWrite(
        source_snapshot=snapshot,
        projection=projected,
        scope_decision=scope_decision,
    )


def snapshot_record_for(write, *, record_id="snapshot-01"):
    return WorldModelSnapshotRecord.from_write(
        write,
        record_id=record_id,
        recorded_at=NOW,
    )


def projection_record_for(write, snapshot_record, *, record_id="projection-01"):
    return WorldModelProjectionRecord(
        record_id=record_id,
        snapshot_record_id=snapshot_record.record_id,
        scope=snapshot_record.scope,
        projection=write.projection,
        recorded_at=NOW,
        record_version=1,
    )


def view_for(write, *, record_id="snapshot-01", projection_id="projection-01"):
    snapshot_record = snapshot_record_for(write, record_id=record_id)
    active_projection = projection_record_for(
        write,
        snapshot_record,
        record_id=projection_id,
    )
    return WorldModelSnapshotView(
        snapshot=snapshot_record,
        active_projection=active_projection,
    )


def test_canonical_hash_excludes_observation_and_collection_times():
    first = observation(observed_at=NOW)
    later = observation(observed_at=NOW + timedelta(minutes=5))

    assert canonical_observation_hash(first) == canonical_observation_hash(later)


def test_canonical_hash_changes_when_semantic_observation_content_changes():
    first = observation()
    changed = first.model_copy(
        update={"attributes": {"speed_mps": 121.0, "grounded": False}}
    )

    assert canonical_observation_hash(first) != canonical_observation_hash(changed)


def test_canonical_hash_ignores_evidence_collection_timestamp():
    first = observation()
    evidence = first.evidence[0].model_copy(
        update={"collected_at": NOW + timedelta(minutes=5)}
    )
    recollected = first.model_copy(update={"evidence": (evidence,)})

    assert canonical_observation_hash(first) == canonical_observation_hash(recollected)


def test_world_model_write_binds_authorized_scope_source_entity_time_and_hash():
    write = write_for()

    assert write.scope == write.scope_decision.scope
    assert write.source_snapshot_hash == write.projection.snapshot_content_hash
    assert write.idempotency_key != write.projection_idempotency_key


@pytest.mark.parametrize("invalid_reason", ["quarantined", "projection_disabled"])
def test_world_model_write_rejects_sources_not_authorized_for_projection(invalid_reason):
    snapshot = observation()
    if invalid_reason == "quarantined":
        scope_decision = SourceScopeDecision.quarantined(
            snapshot.source_id,
            ScopeDecisionReason.UNKNOWN_SOURCE,
            policy_id="jarvis.source-scope",
            policy_version="v1",
        )
    else:
        scope_decision = decision(projection_allowed=False)

    with pytest.raises(ValidationError, match="authorized"):
        WorldModelWrite(
            source_snapshot=snapshot,
            projection=projection(snapshot, decision()),
            scope_decision=scope_decision,
        )


@pytest.mark.parametrize(
    ("case", "expected_error"),
    [
        ("scope", "scope"),
        ("source", "source"),
        ("entity", "entity"),
        ("observed_at", "observed_at"),
        ("content_hash", "content hash"),
    ],
)
def test_world_model_write_rejects_mismatched_projection(case, expected_error):
    snapshot = observation()
    scope_decision = decision()
    projected_snapshot = snapshot
    projected_scope = scope_decision.scope.scope_id
    supplied_hash = canonical_observation_hash(snapshot)

    if case == "scope":
        projected_scope = "other_scope"
    elif case == "source":
        projected_snapshot = observation(source_id="radar-b")
    elif case == "entity":
        projected_snapshot = observation(entity_id="aircraft-02")
    elif case == "observed_at":
        projected_snapshot = observation(observed_at=NOW + timedelta(seconds=1))
    elif case == "content_hash":
        supplied_hash = sha256(b"unrelated").hexdigest()

    projected = projection(
        projected_snapshot,
        scope_decision,
        scope_id=projected_scope,
        snapshot_hash=supplied_hash,
    )
    with pytest.raises(ValidationError, match=expected_error):
        WorldModelWrite(
            source_snapshot=snapshot,
            projection=projected,
            scope_decision=scope_decision,
        )


def test_world_model_write_rejects_shared_identity_outside_scope_allowlist():
    snapshot = observation()
    scope_decision = decision()
    claim = CanonicalIdentityClaim(
        namespace=SHARED_NAMESPACE,
        key_digest=sha256(b"aircraft-01").hexdigest(),
        method="icao24",
        version="v1",
    )
    projected = projection(
        snapshot,
        scope_decision,
        identity_claim=claim,
        projector_namespaces=(SHARED_NAMESPACE,),
    )

    with pytest.raises(ValidationError, match="allowlisted"):
        WorldModelWrite(
            source_snapshot=snapshot,
            projection=projected,
            scope_decision=scope_decision,
        )


def test_world_model_write_accepts_only_explicitly_allowlisted_shared_identity():
    snapshot = observation()
    scope_decision = decision(namespaces=(SHARED_NAMESPACE,))
    claim = CanonicalIdentityClaim(
        namespace=SHARED_NAMESPACE,
        key_digest=sha256(b"aircraft-01").hexdigest(),
        method="icao24",
        version="v1",
    )

    write = write_for(
        snapshot=snapshot,
        scope_decision=scope_decision,
        projection_override=projection(
            snapshot,
            scope_decision,
            identity_claim=claim,
        ),
    )

    assert write.projection.identity_kind == "shared"


def test_source_event_key_is_stable_across_projector_versions():
    snapshot = observation()
    scope_decision = decision()
    first = write_for(snapshot=snapshot, scope_decision=scope_decision)
    upgraded = write_for(
        snapshot=snapshot,
        scope_decision=scope_decision,
        projection_override=projection(
            snapshot,
            scope_decision,
            projector_version="v2",
        ),
    )

    assert first.idempotency_key == upgraded.idempotency_key
    assert first.projection_idempotency_key != upgraded.projection_idempotency_key


def test_source_event_key_is_stable_for_content_change_but_hash_detects_conflict():
    snapshot = observation()
    changed = snapshot.model_copy(
        update={"attributes": {"speed_mps": 121.0, "grounded": False}}
    )
    first = write_for(snapshot=snapshot)
    changed_write = write_for(snapshot=changed)

    assert first.idempotency_key == changed_write.idempotency_key
    assert first.source_snapshot_hash != changed_write.source_snapshot_hash


def test_source_event_key_changes_for_new_observation_instant_and_scope():
    first = write_for(snapshot=observation(observed_at=NOW))
    later = write_for(snapshot=observation(observed_at=NOW + timedelta(seconds=1)))
    other_scope = write_for(
        snapshot=observation(),
        scope_decision=decision(scope_id="user_opaque_02"),
    )

    assert first.idempotency_key != later.idempotency_key
    assert first.idempotency_key != other_scope.idempotency_key


def test_snapshot_record_contains_source_evidence_but_no_projection_version():
    write = write_for()
    record = snapshot_record_for(write)

    assert record.source_snapshot == write.source_snapshot
    assert record.scope == write.scope
    assert record.content_hash == write.source_snapshot_hash
    assert not hasattr(record, "projection")


def test_snapshot_record_rejects_scope_or_source_decision_mismatch():
    write = write_for()
    with pytest.raises(ValidationError, match="authorized source scope"):
        WorldModelSnapshotRecord(
            record_id="snapshot-01",
            scope=ScopeReference(scope_class=ScopeClass.USER, scope_id="other_scope"),
            source_snapshot=write.source_snapshot,
            scope_decision=write.scope_decision,
            idempotency_key=write.idempotency_key,
            content_hash=write.source_snapshot_hash,
            recorded_at=NOW,
            record_version=1,
        )


def test_projection_record_is_separate_and_references_snapshot():
    write = write_for()
    snapshot_record = snapshot_record_for(write)
    projection_record = projection_record_for(write, snapshot_record)

    assert projection_record.snapshot_record_id == snapshot_record.record_id
    assert projection_record.projection == write.projection


def test_snapshot_view_requires_projection_for_same_snapshot_and_scope():
    write = write_for()
    view = view_for(write)

    assert view.snapshot.record_id == view.active_projection.snapshot_record_id


def test_snapshot_view_rejects_projection_for_another_snapshot():
    write = write_for()
    snapshot_record = snapshot_record_for(write)
    projection_record = projection_record_for(
        write,
        snapshot_record,
    ).model_copy(update={"snapshot_record_id": "another-snapshot"})

    with pytest.raises(ValidationError, match="this snapshot"):
        WorldModelSnapshotView(
            snapshot=snapshot_record,
            active_projection=projection_record,
        )


def test_persist_result_inserted_returns_both_independent_records():
    write = write_for()
    snapshot_record = snapshot_record_for(write)
    projection_record = projection_record_for(write, snapshot_record)
    result = WorldModelPersistResult(
        status=WorldModelPersistStatus.INSERTED,
        snapshot_record=snapshot_record,
        projection_record=projection_record,
        snapshot_inserted=True,
        projection_inserted=True,
    )

    assert result.snapshot_inserted is True
    assert result.projection_inserted is True


def test_persist_result_duplicate_does_not_insert_either_record():
    write = write_for()
    snapshot_record = snapshot_record_for(write)
    projection_record = projection_record_for(write, snapshot_record)
    result = WorldModelPersistResult(
        status=WorldModelPersistStatus.DUPLICATE,
        snapshot_record=snapshot_record,
        projection_record=projection_record,
    )

    assert result.status is WorldModelPersistStatus.DUPLICATE


def test_persist_result_reprojected_adds_version_without_rewriting_snapshot():
    write = write_for()
    snapshot_record = snapshot_record_for(write)
    upgraded = projection(
        write.source_snapshot,
        write.scope_decision,
        projector_version="v2",
    )
    upgraded_write = write_for(
        snapshot=write.source_snapshot,
        scope_decision=write.scope_decision,
        projection_override=upgraded,
    )
    projection_record = projection_record_for(
        upgraded_write,
        snapshot_record,
        record_id="projection-v2",
    )
    result = WorldModelPersistResult(
        status=WorldModelPersistStatus.REPROJECTED,
        snapshot_record=snapshot_record,
        projection_record=projection_record,
        projection_inserted=True,
    )

    assert result.snapshot_record.record_id == snapshot_record.record_id
    assert result.projection_record.projection.projector_version == "v2"


def test_persist_result_conflict_returns_no_partial_records():
    with pytest.raises(ValidationError, match="cannot expose persisted records"):
        WorldModelPersistResult(
            status=WorldModelPersistStatus.IDEMPOTENCY_CONFLICT,
            snapshot_record=snapshot_record_for(write_for()),
        )


def test_persist_result_in_progress_requires_bounded_retry_delay():
    with pytest.raises(ValidationError, match="retry_after_seconds"):
        WorldModelPersistResult(status=WorldModelPersistStatus.IN_PROGRESS)

    result = WorldModelPersistResult(
        status=WorldModelPersistStatus.IN_PROGRESS,
        retry_after_seconds=2,
    )
    assert result.retry_after_seconds == 2


def test_snapshot_page_contains_only_same_scope_and_canonical_entity():
    scope_decision = decision()
    first_write = write_for(
        snapshot=observation(observed_at=NOW - timedelta(minutes=2)),
        scope_decision=scope_decision,
    )
    second_write = write_for(
        snapshot=observation(observed_at=NOW - timedelta(minutes=1)),
        scope_decision=scope_decision,
    )
    first = view_for(first_write, record_id="snapshot-01")
    second = view_for(second_write, record_id="snapshot-02")
    cursor = WorldModelSnapshotCursor(
        observed_at=second.active_projection.projection.observed_at,
        record_id=second.snapshot.record_id,
    )

    page = WorldModelSnapshotPage(
        scope=scope_decision.scope,
        entity_id=first.active_projection.projection.entity_id,
        records=(first, second),
        next_cursor=cursor,
        has_more=True,
    )

    assert page.records == (first, second)


def test_snapshot_page_rejects_cross_scope_or_entity_records():
    first = view_for(
        write_for(scope_decision=decision(scope_id="user_opaque_01")),
        record_id="snapshot-01",
    )
    other_scope = view_for(
        write_for(scope_decision=decision(scope_id="user_opaque_02")),
        record_id="snapshot-02",
    )
    with pytest.raises(ValidationError, match="another scope"):
        WorldModelSnapshotPage(
            scope=first.snapshot.scope,
            entity_id=first.active_projection.projection.entity_id,
            records=(first, other_scope),
            next_cursor=None,
            has_more=False,
        )


def test_snapshot_page_rejects_unordered_records_and_inconsistent_cursor():
    scope_decision = decision()
    first = view_for(
        write_for(
            snapshot=observation(observed_at=NOW - timedelta(minutes=2)),
            scope_decision=scope_decision,
        ),
        record_id="snapshot-01",
    )
    second = view_for(
        write_for(
            snapshot=observation(observed_at=NOW - timedelta(minutes=1)),
            scope_decision=scope_decision,
        ),
        record_id="snapshot-02",
    )
    with pytest.raises(ValidationError, match="ordered"):
        WorldModelSnapshotPage(
            scope=scope_decision.scope,
            entity_id=first.active_projection.projection.entity_id,
            records=(second, first),
            next_cursor=None,
            has_more=False,
        )
    with pytest.raises(ValidationError, match="final record"):
        WorldModelSnapshotPage(
            scope=scope_decision.scope,
            entity_id=first.active_projection.projection.entity_id,
            records=(first, second),
            next_cursor=WorldModelSnapshotCursor(
                observed_at=first.active_projection.projection.observed_at,
                record_id=first.snapshot.record_id,
            ),
            has_more=True,
        )


def test_promotion_command_targets_one_snapshot_and_requires_new_version():
    write = write_for()
    snapshot_record = snapshot_record_for(write)
    replacement = projection(
        write.source_snapshot,
        write.scope_decision,
        projector_version="v2",
    )

    command = WorldModelPromotionCommand(
        snapshot_record_id=snapshot_record.record_id,
        scope_decision=write.scope_decision,
        expected_projector_version="v1",
        replacement=replacement,
    )

    assert command.snapshot_record_id == snapshot_record.record_id


def test_promotion_command_rejects_unallowlisted_shared_identity():
    write = write_for()
    snapshot_record = snapshot_record_for(write)
    claim = CanonicalIdentityClaim(
        namespace=SHARED_NAMESPACE,
        key_digest=sha256(b"aircraft-01").hexdigest(),
        method="icao24",
        version="v1",
    )
    replacement = projection(
        write.source_snapshot,
        write.scope_decision,
        projector_version="v2",
        identity_claim=claim,
        projector_namespaces=(SHARED_NAMESPACE,),
    )

    with pytest.raises(ValidationError, match="allowlisted"):
        WorldModelPromotionCommand(
            snapshot_record_id=snapshot_record.record_id,
            scope_decision=write.scope_decision,
            expected_projector_version="v1",
            replacement=replacement,
        )


def test_promotion_result_requires_matching_active_projection_version():
    write = write_for()
    snapshot_record = snapshot_record_for(write)
    active = projection_record_for(write, snapshot_record)

    with pytest.raises(ValidationError, match="match the active projection"):
        WorldModelPromotionResult(
            status=WorldModelPromotionStatus.PROMOTED,
            current_projector_version="v2",
            active_projection=active,
        )


def test_promotion_result_version_conflict_reports_current_version():
    result = WorldModelPromotionResult(
        status=WorldModelPromotionStatus.VERSION_CONFLICT,
        current_projector_version="v3",
    )

    assert result.current_projector_version == "v3"


def test_repository_port_exposes_persist_replay_read_and_cas_without_mutation_methods():
    required = {
        "persist",
        "get_snapshot_by_idempotency_key",
        "list_snapshots",
        "get_active_projection",
        "promote_projection",
    }
    methods = {
        name
        for name, value in WorldModelRepository.__dict__.items()
        if callable(value) and not name.startswith("_")
    }

    assert required <= methods
    assert "delete" not in methods
    assert "update" not in methods



def test_snapshot_view_rejects_shared_identity_not_allowlisted_by_snapshot_policy():
    snapshot = observation()
    scope_decision = decision()
    write = write_for(snapshot=snapshot, scope_decision=scope_decision)
    snapshot_record = snapshot_record_for(write)
    claim = CanonicalIdentityClaim(
        namespace=SHARED_NAMESPACE,
        key_digest=sha256(b"aircraft-01").hexdigest(),
        method="icao24",
        version="v1",
    )
    shared_projection = projection(
        snapshot,
        scope_decision,
        identity_claim=claim,
        projector_namespaces=(SHARED_NAMESPACE,),
    )
    projection_record = WorldModelProjectionRecord(
        record_id="projection-shared",
        snapshot_record_id=snapshot_record.record_id,
        scope=snapshot_record.scope,
        projection=shared_projection,
        recorded_at=NOW,
        record_version=1,
    )

    with pytest.raises(ValidationError, match="not allowlisted"):
        WorldModelSnapshotView(
            snapshot=snapshot_record,
            active_projection=projection_record,
        )
