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
from app.domain.intelligence.world_model import (
    CanonicalIdentityClaim,
    WorldModelProjector,
)
from app.domain.intelligence.world_model_repository import (
    WorldModelAppendResult,
    WorldModelAppendStatus,
    WorldModelPromotionCommand,
    WorldModelPromotionResult,
    WorldModelPromotionStatus,
    WorldModelSnapshotCursor,
    WorldModelSnapshotPage,
    WorldModelSnapshotRecord,
    WorldModelWrite,
    canonical_observation_hash,
)


NOW = datetime(2026, 12, 6, 17, 0, tzinfo=timezone.utc)
SHARED_NAMESPACE = "urn:jarvis:public:aircraft"


def observation(
    *,
    source_id="radar-a",
    entity_id="aircraft-01",
    observed_at=NOW,
):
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


def write_for(
    *,
    snapshot=None,
    scope_decision=None,
    projection_override=None,
):
    snapshot = snapshot or observation()
    scope_decision = scope_decision or decision()
    projected = projection_override or projection(snapshot, scope_decision)
    return WorldModelWrite(
        source_snapshot=snapshot,
        projection=projected,
        scope_decision=scope_decision,
    )


def record_for(snapshot, scope_decision, *, record_id="record-01"):
    write = write_for(snapshot=snapshot, scope_decision=scope_decision)
    return WorldModelSnapshotRecord(
        record_id=record_id,
        write=write,
        recorded_at=NOW,
        record_version=1,
    )


def test_canonical_snapshot_hash_normalizes_equivalent_utc_instants():
    offset = timezone(timedelta(hours=-4))
    local_time = datetime(2026, 12, 6, 13, 0, tzinfo=offset)
    utc_time = datetime(2026, 12, 6, 17, 0, tzinfo=timezone.utc)

    assert canonical_observation_hash(observation(observed_at=local_time)) == (
        canonical_observation_hash(observation(observed_at=utc_time))
    )


def test_canonical_snapshot_hash_changes_when_observation_content_changes():
    first = observation()
    changed = observation(entity_id="aircraft-02")

    assert canonical_observation_hash(first) != canonical_observation_hash(changed)


def test_world_model_write_accepts_authorized_provider_projection():
    value = write_for()

    assert value.scope_decision.status is ScopeDecisionStatus.AUTHORIZED
    assert value.projection.scope_id == value.scope_decision.scope.scope_id
    assert value.projection.snapshot_content_hash == canonical_observation_hash(
        value.source_snapshot
    )


def test_world_model_write_rejects_quarantined_source():
    snapshot = observation()
    quarantined = SourceScopeDecision.quarantined(
        snapshot.source_id,
        ScopeDecisionReason.UNKNOWN_SOURCE,
        policy_id="jarvis.source-scope",
        policy_version="v1",
    )
    projected = projection(
        snapshot,
        decision(),
    )

    with pytest.raises(ValidationError, match="authorized"):
        WorldModelWrite(
            source_snapshot=snapshot,
            projection=projected,
            scope_decision=quarantined,
        )


def test_world_model_write_rejects_projection_disabled_by_source_policy():
    snapshot = observation()
    disabled = decision(projection_allowed=False)
    projected = projection(snapshot, decision())

    with pytest.raises(ValidationError, match="authorized"):
        WorldModelWrite(
            source_snapshot=snapshot,
            projection=projected,
            scope_decision=disabled,
        )


def test_world_model_write_rejects_scope_mismatch():
    snapshot = observation()
    scope_decision = decision()
    projected = projection(snapshot, scope_decision, scope_id="other_scope")

    with pytest.raises(ValidationError, match="scope"):
        WorldModelWrite(
            source_snapshot=snapshot,
            projection=projected,
            scope_decision=scope_decision,
        )


def test_world_model_write_rejects_source_mismatch():
    snapshot = observation(source_id="radar-b")
    scope_decision = decision(source_id="radar-a")
    projected = projection(snapshot, scope_decision)

    with pytest.raises(ValidationError, match="source"):
        WorldModelWrite(
            source_snapshot=snapshot,
            projection=projected,
            scope_decision=scope_decision,
        )


def test_world_model_write_rejects_provider_entity_mismatch():
    snapshot = observation(entity_id="aircraft-01")
    other_snapshot = observation(entity_id="aircraft-02")
    scope_decision = decision()
    projected = projection(other_snapshot, scope_decision)

    with pytest.raises(ValidationError, match="entity"):
        WorldModelWrite(
            source_snapshot=snapshot,
            projection=projected,
            scope_decision=scope_decision,
        )


def test_world_model_write_rejects_observation_time_mismatch():
    snapshot = observation()
    later = observation(observed_at=NOW + timedelta(seconds=1))
    scope_decision = decision()
    projected = projection(later, scope_decision)

    with pytest.raises(ValidationError, match="observed_at"):
        WorldModelWrite(
            source_snapshot=snapshot,
            projection=projected,
            scope_decision=scope_decision,
        )


def test_world_model_write_rejects_snapshot_hash_not_bound_to_snapshot():
    snapshot = observation()
    scope_decision = decision()
    projected = projection(
        snapshot,
        scope_decision,
        snapshot_hash=sha256(b"unrelated").hexdigest(),
    )

    with pytest.raises(ValidationError, match="content hash"):
        WorldModelWrite(
            source_snapshot=snapshot,
            projection=projected,
            scope_decision=scope_decision,
        )


def test_world_model_write_rejects_shared_identity_outside_scope_allowlist():
    snapshot = observation()
    scope_decision = decision(namespaces=())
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

    value = write_for(
        snapshot=snapshot,
        scope_decision=scope_decision,
        projection_override=projection(
            snapshot,
            scope_decision,
            identity_claim=claim,
        ),
    )

    assert value.projection.identity_kind == "shared"
    assert value.projection.identity_namespace == SHARED_NAMESPACE


def test_append_result_inserted_requires_matching_record():
    record = record_for(observation(), decision())

    result = WorldModelAppendResult(
        status=WorldModelAppendStatus.INSERTED,
        scope=record.write.scope_decision.scope,
        idempotency_key=record.write.idempotency_key,
        record=record,
    )

    assert result.record == record


def test_append_result_duplicate_is_a_successful_idempotent_replay():
    record = record_for(observation(), decision())

    result = WorldModelAppendResult(
        status=WorldModelAppendStatus.DUPLICATE,
        scope=record.write.scope_decision.scope,
        idempotency_key=record.write.idempotency_key,
        record=record,
    )

    assert result.status is WorldModelAppendStatus.DUPLICATE


def test_append_result_conflict_never_returns_a_replacement_record():
    with pytest.raises(ValidationError, match="conflict"):
        WorldModelAppendResult(
            status=WorldModelAppendStatus.IDEMPOTENCY_CONFLICT,
            scope=ScopeReference(scope_class=ScopeClass.USER, scope_id="user_opaque_01"),
            idempotency_key=sha256(b"key").hexdigest(),
            record=record_for(observation(), decision()),
        )


def test_append_result_rejects_record_from_another_scope():
    record = record_for(
        observation(),
        decision(scope_id="user_opaque_02"),
    )

    with pytest.raises(ValidationError, match="scope"):
        WorldModelAppendResult(
            status=WorldModelAppendStatus.INSERTED,
            scope=ScopeReference(scope_class=ScopeClass.USER, scope_id="user_opaque_01"),
            idempotency_key=record.write.idempotency_key,
            record=record,
        )


def test_snapshot_record_requires_timezone_aware_recorded_at():
    write = write_for()

    with pytest.raises(ValidationError, match="timezone-aware"):
        WorldModelSnapshotRecord(
            record_id="record-01",
            write=write,
            recorded_at=datetime(2026, 12, 6, 17, 0),
            record_version=1,
        )


def test_snapshot_page_enforces_exact_scope_entity_and_stable_order():
    first_snapshot = observation(observed_at=NOW - timedelta(minutes=2))
    second_snapshot = observation(observed_at=NOW - timedelta(minutes=1))
    scope_decision = decision()
    first = record_for(first_snapshot, scope_decision, record_id="record-01")
    second = record_for(second_snapshot, scope_decision, record_id="record-02")
    cursor = WorldModelSnapshotCursor(
        observed_at=second.write.projection.observed_at,
        record_id=second.record_id,
    )

    page = WorldModelSnapshotPage(
        scope=scope_decision.scope,
        entity_id=first.write.projection.entity_id,
        records=(first, second),
        next_cursor=cursor,
        has_more=True,
    )

    assert page.records == (first, second)
    assert page.next_cursor == cursor


def test_snapshot_page_rejects_records_from_another_scope():
    first = record_for(observation(), decision(scope_id="user_opaque_01"))
    second = record_for(observation(), decision(scope_id="user_opaque_02"), record_id="record-02")

    with pytest.raises(ValidationError, match="scope"):
        WorldModelSnapshotPage(
            scope=first.write.scope_decision.scope,
            entity_id=first.write.projection.entity_id,
            records=(first, second),
            next_cursor=None,
            has_more=False,
        )


def test_snapshot_page_rejects_non_deterministic_record_order():
    first_snapshot = observation(observed_at=NOW - timedelta(minutes=2))
    second_snapshot = observation(observed_at=NOW - timedelta(minutes=1))
    scope_decision = decision()
    first = record_for(first_snapshot, scope_decision, record_id="record-01")
    second = record_for(second_snapshot, scope_decision, record_id="record-02")

    with pytest.raises(ValidationError, match="ordered"):
        WorldModelSnapshotPage(
            scope=scope_decision.scope,
            entity_id=first.write.projection.entity_id,
            records=(second, first),
            next_cursor=None,
            has_more=False,
        )


def test_snapshot_page_requires_cursor_only_when_more_records_exist():
    first = record_for(observation(), decision())

    with pytest.raises(ValidationError, match="cursor"):
        WorldModelSnapshotPage(
            scope=first.write.scope_decision.scope,
            entity_id=first.write.projection.entity_id,
            records=(first,),
            next_cursor=None,
            has_more=True,
        )


def test_projection_promotion_requires_authorized_same_scope_entity_and_version():
    snapshot = observation()
    scope_decision = decision()
    replacement = projection(
        snapshot,
        scope_decision,
        projector_version="v2",
    )

    command = WorldModelPromotionCommand(
        scope_decision=scope_decision,
        expected_projector_version="v1",
        replacement=replacement,
    )

    assert command.replacement.projector_version == "v2"


def test_projection_promotion_rejects_scope_mismatch():
    snapshot = observation()
    scope_decision = decision()
    replacement = projection(snapshot, scope_decision, scope_id="other_scope")

    with pytest.raises(ValidationError, match="scope"):
        WorldModelPromotionCommand(
            scope_decision=scope_decision,
            expected_projector_version="v1",
            replacement=replacement,
        )


def test_projection_promotion_rejects_unallowlisted_shared_identity():
    snapshot = observation()
    scope_decision = decision()
    claim = CanonicalIdentityClaim(
        namespace=SHARED_NAMESPACE,
        key_digest=sha256(b"aircraft-01").hexdigest(),
        method="icao24",
        version="v1",
    )
    replacement = projection(
        snapshot,
        scope_decision,
        projector_version="v2",
        identity_claim=claim,
        projector_namespaces=(SHARED_NAMESPACE,),
    )

    with pytest.raises(ValidationError, match="allowlisted"):
        WorldModelPromotionCommand(
            scope_decision=scope_decision,
            expected_projector_version="v1",
            replacement=replacement,
        )


def test_promotion_result_promoted_requires_active_projection():
    with pytest.raises(ValidationError, match="active projection"):
        WorldModelPromotionResult(
            status=WorldModelPromotionStatus.PROMOTED,
            current_projector_version="v2",
            active_projection=None,
        )


def test_promotion_result_version_conflict_reports_current_version():
    result = WorldModelPromotionResult(
        status=WorldModelPromotionStatus.VERSION_CONFLICT,
        current_projector_version="v3",
        active_projection=None,
    )

    assert result.current_projector_version == "v3"



def test_snapshot_page_rejects_another_entity_inside_the_same_scope():
    first = record_for(
        observation(entity_id="aircraft-01"),
        decision(),
        record_id="record-01",
    )
    second = record_for(
        observation(entity_id="aircraft-02"),
        decision(),
        record_id="record-02",
    )

    with pytest.raises(ValidationError, match="another entity"):
        WorldModelSnapshotPage(
            scope=first.write.scope_decision.scope,
            entity_id=first.write.projection.entity_id,
            records=(first, second),
            next_cursor=None,
            has_more=False,
        )


def test_append_result_inserted_requires_the_durable_record():
    scope = ScopeReference(scope_class=ScopeClass.USER, scope_id="user_opaque_01")

    with pytest.raises(ValidationError, match="require the stored record"):
        WorldModelAppendResult(
            status=WorldModelAppendStatus.INSERTED,
            scope=scope,
            idempotency_key=sha256(b"missing-record").hexdigest(),
            record=None,
        )


def test_projection_promotion_rejects_source_mismatch():
    scope_decision = decision(source_id="radar-a")
    other_snapshot = observation(source_id="radar-b")
    replacement = projection(other_snapshot, scope_decision, projector_version="v2")

    with pytest.raises(ValidationError, match="another source"):
        WorldModelPromotionCommand(
            scope_decision=scope_decision,
            expected_projector_version="v1",
            replacement=replacement,
        )


def test_promotion_result_rejects_version_different_from_active_projection():
    active = projection(
        observation(),
        decision(),
        projector_version="v2",
    )

    with pytest.raises(ValidationError, match="match the active projection"):
        WorldModelPromotionResult(
            status=WorldModelPromotionStatus.PROMOTED,
            current_projector_version="v3",
            active_projection=active,
        )


def test_repository_port_exposes_scoped_append_replay_read_and_cas_only():
    required = {
        "append_snapshot",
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



def test_source_event_idempotency_key_is_stable_across_projector_upgrades():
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


def test_reused_source_event_key_with_changed_content_has_a_different_content_hash():
    snapshot = observation()
    changed = snapshot.model_copy(
        update={"attributes": {"speed_mps": 121.0, "grounded": False}}
    )
    first = write_for(snapshot=snapshot)
    changed_write = write_for(snapshot=changed)

    assert first.idempotency_key == changed_write.idempotency_key
    assert first.source_snapshot_hash != changed_write.source_snapshot_hash


def test_source_event_idempotency_key_is_scope_isolated():
    snapshot = observation()
    first = write_for(snapshot=snapshot, scope_decision=decision(scope_id="user_opaque_01"))
    second = write_for(snapshot=snapshot, scope_decision=decision(scope_id="user_opaque_02"))

    assert first.idempotency_key != second.idempotency_key


def test_in_flight_duplicate_returns_bounded_retry_contract():
    scope = ScopeReference(scope_class=ScopeClass.USER, scope_id="user_opaque_01")
    result = WorldModelAppendResult(
        status=WorldModelAppendStatus.IN_PROGRESS,
        scope=scope,
        idempotency_key=sha256(b"in-flight").hexdigest(),
        retry_after_seconds=2,
    )

    assert result.retry_after_seconds == 2


def test_in_flight_duplicate_requires_retry_delay():
    scope = ScopeReference(scope_class=ScopeClass.USER, scope_id="user_opaque_01")

    with pytest.raises(ValidationError, match="retry_after_seconds"):
        WorldModelAppendResult(
            status=WorldModelAppendStatus.IN_PROGRESS,
            scope=scope,
            idempotency_key=sha256(b"in-flight").hexdigest(),
        )



def test_semantic_snapshot_hash_ignores_collection_timestamp():
    snapshot = observation()
    changed_evidence = snapshot.evidence[0].model_copy(
        update={"collected_at": NOW + timedelta(minutes=5)}
    )
    recollected = snapshot.model_copy(update={"evidence": (changed_evidence,)})

    assert canonical_observation_hash(snapshot) == canonical_observation_hash(recollected)
    assert write_for(snapshot=snapshot).idempotency_key == write_for(
        snapshot=recollected
    ).idempotency_key


def test_source_event_idempotency_key_changes_for_a_new_observation_instant():
    first = write_for(snapshot=observation(observed_at=NOW))
    later = write_for(snapshot=observation(observed_at=NOW + timedelta(seconds=1)))

    assert first.idempotency_key != later.idempotency_key
    assert first.source_snapshot_hash == later.source_snapshot_hash
