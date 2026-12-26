"""Unit tests for SupabaseWorldModelRepository RPC/read mapping.

The real transactional semantics are proven against disposable
PostgreSQL/PostgREST in test_world_model_persist_e2e_postgres.py; here a
fake client proves payload construction, result mapping for every
status, scoped read filters and sanitized failures.
"""

from __future__ import annotations

from datetime import datetime, timezone
from types import SimpleNamespace

import pytest

from app.adapters.infrastructure.intelligence.supabase_world_model_repository import (
    PERSIST_RPC,
    SupabaseWorldModelRepository,
    WorldModelPersistenceError,
)
from app.domain.intelligence.contracts import (
    ConfidenceDimension,
    IntelligenceEvidence,
    IntelligenceObservation,
    ObservationConfidenceProfile,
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
    WorldModelPersistStatus,
    WorldModelPromotionCommand,
    WorldModelPromotionStatus,
    WorldModelWrite,
    canonical_observation_hash,
)

NOW = datetime(2026, 12, 12, 17, 0, tzinfo=timezone.utc)


def make_write(*, projector_version="v1", scope_id="user_opaque_01",
               scope_class=ScopeClass.USER, attributes=None, confidence=None):
    snapshot = IntelligenceObservation(
        observation_id="radar-a:aircraft-01",
        source_id="radar-a",
        entity_type="aircraft",
        entity_id="aircraft-01",
        observed_at=NOW,
        attributes=attributes or {"speed_mps": 120.5},
        confidence=confidence,
        evidence=(
            IntelligenceEvidence(
                source_id="radar-a",
                source_name="Radar A",
                url="https://radar.example/aircraft/01",
                collected_at=NOW,
                license_or_terms="fixture",
            ),
        ),
    )
    decision = SourceScopeDecision(
        status=ScopeDecisionStatus.AUTHORIZED,
        reason=ScopeDecisionReason.CLASSIFIED,
        source_id="radar-a",
        scope=ScopeReference(scope_class=scope_class, scope_id=scope_id),
        visibility=VisibilityClass.PRIVATE,
        projection_allowed=True,
        retention_policy_id="retention-90d",
        sensitivity_class="personal",
        policy_id="jarvis.source-scope",
        policy_version="v1",
    )
    projector = WorldModelProjector(
        projector_id="world-model", projector_version=projector_version
    )
    projection = projector.project(
        snapshot,
        scope_id=scope_id,
        snapshot_content_hash=canonical_observation_hash(snapshot),
    )
    return WorldModelWrite(
        source_snapshot=snapshot, projection=projection, scope_decision=decision
    )


def rpc_rows(write, *, snapshot_id="snap-1", projection_id="proj-1"):
    """Rows shaped like the RPC's to_jsonb output for this write."""
    scope = write.scope
    projection = write.projection
    snapshot_row = {
        "record_id": snapshot_id,
        "scope_class": scope.scope_class.value,
        "scope_id": scope.scope_id,
        "idempotency_key": write.idempotency_key,
        "content_hash": write.source_snapshot_hash,
        "source_id": "radar-a",
        "entity_type": "aircraft",
        "provider_entity_id": "aircraft-01",
        "observed_at": NOW.isoformat(),
        "scope_decision": write.scope_decision.model_dump(mode="json"),
        "recorded_at": NOW.isoformat(),
        "record_version": 1,
    }
    projection_row = {
        "record_id": projection_id,
        "snapshot_record_id": snapshot_id,
        "scope_class": scope.scope_class.value,
        "scope_id": scope.scope_id,
        "entity_id": projection.entity_id,
        "identity_id": projection.identity_id,
        "identity_namespace": projection.identity_namespace,
        "identity_key_digest": projection.identity_key_digest,
        "identity_kind": projection.identity_kind,
        "identity_method": projection.identity_method,
        "identity_version": projection.identity_version,
        "source_id": projection.source_id,
        "entity_type": projection.entity_type,
        "provider_entity_id": projection.provider_entity_id,
        "observed_at": NOW.isoformat(),
        "snapshot_content_hash": projection.snapshot_content_hash,
        "projector_id": projection.projector_id,
        "projector_version": projection.projector_version,
        "projection_idempotency_key": write.projection_idempotency_key,
        "scope_decision": write.scope_decision.model_dump(mode="json"),
        "recorded_at": NOW.isoformat(),
        "record_version": 1,
    }
    return snapshot_row, projection_row


class FakeRpc:
    def __init__(self, client, name, params):
        self._client = client
        self._name = name
        self._params = params

    def execute(self):
        self._client.calls.append((self._name, self._params))
        if self._client.error is not None:
            raise self._client.error
        return SimpleNamespace(data=self._client.result)


class FakeQuery:
    def __init__(self, client, table):
        self._client = client
        self._table = table
        self.filters = {}

    def select(self, *_args):
        return self

    def eq(self, column, value):
        self.filters[column] = value
        return self

    def in_(self, column, values):
        self.filters[column] = ("in", tuple(values))
        return self

    def execute(self):
        self._client.selects.append((self._table, dict(self.filters)))
        rows = self._client.tables.get(self._table, [])
        def matches(row):
            for column, value in self.filters.items():
                if isinstance(value, tuple) and value and value[0] == "in":
                    if row.get(column) not in value[1]:
                        return False
                elif row.get(column) != value:
                    return False
            return True

        matched = [row for row in rows if matches(row)]
        return SimpleNamespace(data=matched)


class FakeClient:
    def __init__(self, result=None, error=None, tables=None):
        self.result = result
        self.error = error
        self.calls = []
        self.tables = tables or {}
        self.selects = []

    def rpc(self, name, params):
        return FakeRpc(self, name, params)

    def table(self, name):
        return FakeQuery(self, name)


def test_persist_inserted_maps_records_and_payload():
    write = make_write()
    snapshot_row, projection_row = rpc_rows(write)
    client = FakeClient(
        result={
            "status": "inserted",
            "snapshot_inserted": True,
            "projection_inserted": True,
            "snapshot": snapshot_row,
            "projection": projection_row,
        }
    )
    adapter = SupabaseWorldModelRepository(client, lock_timeout_ms=1500)

    result = adapter.persist(write)

    assert result.status is WorldModelPersistStatus.INSERTED
    assert result.snapshot_inserted and result.projection_inserted
    assert result.snapshot_record.record_id == "snap-1"
    assert result.projection_record.snapshot_record_id == "snap-1"
    assert result.projection_record.projection.entity_id == write.projection.entity_id

    (name, params), = client.calls
    assert name == PERSIST_RPC
    payload = params["p_write"]
    assert payload["lock_timeout_ms"] == 1500
    assert payload["scope_class"] == "user"
    assert payload["idempotency_key"] == write.idempotency_key
    assert payload["content_hash"] == write.source_snapshot_hash
    assert payload["projection_idempotency_key"] == write.projection_idempotency_key
    assert payload["evidence_payload"]["observation_id"] == "radar-a:aircraft-01"


@pytest.mark.parametrize(
    ("status", "snapshot_inserted", "projection_inserted"),
    [
        ("duplicate", False, False),
        ("reprojected", False, True),
    ],
)
def test_persist_duplicate_and_reprojected_mapping(
    status, snapshot_inserted, projection_inserted
):
    write = make_write()
    snapshot_row, projection_row = rpc_rows(write)
    client = FakeClient(
        result={
            "status": status,
            "snapshot_inserted": snapshot_inserted,
            "projection_inserted": projection_inserted,
            "snapshot": snapshot_row,
            "projection": projection_row,
        }
    )
    result = SupabaseWorldModelRepository(client).persist(write)
    assert result.status is WorldModelPersistStatus(status)
    assert result.snapshot_inserted is snapshot_inserted
    assert result.projection_inserted is projection_inserted


def test_persist_conflict_and_in_progress_expose_no_records():
    write = make_write()
    conflict = SupabaseWorldModelRepository(
        FakeClient(result={"status": "idempotency_conflict"})
    ).persist(write)
    assert conflict.status is WorldModelPersistStatus.IDEMPOTENCY_CONFLICT
    assert conflict.snapshot_record is None

    in_progress = SupabaseWorldModelRepository(
        FakeClient(result={"status": "in_progress", "retry_after_seconds": 2})
    ).persist(write)
    assert in_progress.status is WorldModelPersistStatus.IN_PROGRESS
    assert in_progress.retry_after_seconds == 2


def test_persist_failure_is_sanitized():
    write = make_write()
    client = FakeClient(error=RuntimeError("secret-token-xyz connection failed"))
    with pytest.raises(WorldModelPersistenceError) as excinfo:
        SupabaseWorldModelRepository(client).persist(write)
    assert "secret-token-xyz" not in str(excinfo.value)


def test_persist_rejects_invalid_result_and_write_type():
    write = make_write()
    with pytest.raises(WorldModelPersistenceError):
        SupabaseWorldModelRepository(FakeClient(result={"nope": 1})).persist(write)
    with pytest.raises(TypeError):
        SupabaseWorldModelRepository(FakeClient()).persist(object())


def _tables_for(write):
    snapshot_row, projection_row = rpc_rows(write)
    return {
        "world_model_snapshots": [snapshot_row],
        "world_model_active_projections": [
            {
                "snapshot_record_id": "snap-1",
                "projection_record_id": "proj-1",
                "projector_version": "v1",
            }
        ],
        "world_model_projections": [projection_row],
        "intelligence_observation_snapshots": [
            {
                "source_id": write.source_snapshot.source_id,
                "entity_type": write.source_snapshot.entity_type,
                "entity_id": write.source_snapshot.entity_id,
                "observed_at": NOW.isoformat(),
                "content_hash": write.source_snapshot_hash,
                "payload": write.source_snapshot.model_dump(mode="json"),
            }
        ],
    }


def test_get_snapshot_by_idempotency_key_scoped_view_and_miss():
    write = make_write()
    scope = write.scope
    client = FakeClient(tables=_tables_for(write))
    adapter = SupabaseWorldModelRepository(client)

    view = adapter.get_snapshot_by_idempotency_key(scope, write.idempotency_key)
    assert view.snapshot.record_id == "snap-1"
    assert view.active_projection.record_id == "proj-1"
    # Every read is pinned to the exact scope.
    assert client.selects[0][1]["scope_class"] == "user"
    assert client.selects[0][1]["scope_id"] == scope.scope_id

    other_scope = ScopeReference(scope_class=ScopeClass.TENANT, scope_id=scope.scope_id)
    assert (
        adapter.get_snapshot_by_idempotency_key(other_scope, write.idempotency_key)
        is None
    )
    assert adapter.get_active_projection(other_scope, "snap-1") is None



def _profile():
    return ObservationConfidenceProfile(
        source_reliability=ConfidenceDimension(
            value=0.95, method="official-public-feed", version="1"
        ),
        observation_confidence=ConfidenceDimension(
            value=0.75, method="weighted-record-completeness", version="1"
        ),
    )


def test_view_exposes_declared_confidence_from_evidence_payload():
    write = make_write(confidence=_profile())
    client = FakeClient(tables=_tables_for(write))
    view = SupabaseWorldModelRepository(
        client
    ).get_snapshot_by_idempotency_key(write.scope, write.idempotency_key)
    assert view.confidence == _profile()
    assert view.confidence.identity_match_confidence is None
    assert view.confidence.assertion_confidence is None


def test_view_legacy_payload_without_profile_exposes_null():
    write = make_write()  # no confidence declared (legacy snapshot)
    client = FakeClient(tables=_tables_for(write))
    view = SupabaseWorldModelRepository(
        client
    ).get_snapshot_by_idempotency_key(write.scope, write.idempotency_key)
    assert view.confidence is None


def test_view_rejects_tampered_evidence_payload():
    write = make_write(confidence=_profile())
    tables = _tables_for(write)
    payload = tables["intelligence_observation_snapshots"][0]["payload"]
    payload["confidence"]["source_reliability"]["value"] = 0.10
    client = FakeClient(tables=tables)
    with pytest.raises(WorldModelPersistenceError):
        SupabaseWorldModelRepository(
            client
        ).get_snapshot_by_idempotency_key(
            write.scope, write.idempotency_key
        )



def test_view_missing_evidence_payload_fails_closed():
    write = make_write(confidence=_profile())
    tables = _tables_for(write)
    tables["intelligence_observation_snapshots"] = []
    client = FakeClient(tables=tables)
    with pytest.raises(WorldModelPersistenceError):
        SupabaseWorldModelRepository(
            client
        ).get_snapshot_by_idempotency_key(
            write.scope, write.idempotency_key
        )


def test_list_snapshots_maps_page_and_cursor():
    write = make_write()
    snapshot_row, projection_row = rpc_rows(write)
    client = FakeClient(
        result={
            "records": [{"snapshot": snapshot_row, "projection": projection_row}],
            "has_more": True,
        },
        tables=_tables_for(write),
    )
    adapter = SupabaseWorldModelRepository(client)
    page = adapter.list_snapshots(
        write.scope, write.projection.entity_id, limit=1
    )
    assert page.has_more
    assert page.next_cursor.record_id == "snap-1"
    (name, params), = client.calls
    assert name == "world_model_list_snapshots"
    assert params["p_limit"] == 1
    with pytest.raises(ValueError):
        adapter.list_snapshots(write.scope, write.projection.entity_id, limit=0)



def test_list_snapshots_exposes_confidence():
    write = make_write(confidence=_profile())
    snapshot_row, projection_row = rpc_rows(write)
    client = FakeClient(
        result={
            "records": [{"snapshot": snapshot_row, "projection": projection_row}],
            "has_more": False,
        },
        tables=_tables_for(write),
    )
    page = SupabaseWorldModelRepository(client).list_snapshots(
        write.scope, write.projection.entity_id, limit=1
    )
    assert page.records[0].confidence == _profile()


def test_promote_projection_status_mapping():
    write = make_write(projector_version="v2")
    command = WorldModelPromotionCommand(
        snapshot_record_id="snap-1",
        scope_decision=write.scope_decision,
        expected_projector_version="v1",
        replacement=write.projection,
    )
    _snapshot_row, projection_row = rpc_rows(write)
    promoted = SupabaseWorldModelRepository(
        FakeClient(
            result={
                "status": "promoted",
                "current_projector_version": "v2",
                "projection": projection_row,
            }
        )
    ).promote_projection(command)
    assert promoted.status is WorldModelPromotionStatus.PROMOTED
    assert promoted.current_projector_version == "v2"

    conflict = SupabaseWorldModelRepository(
        FakeClient(
            result={"status": "version_conflict", "current_projector_version": "v9"}
        )
    ).promote_projection(command)
    assert conflict.status is WorldModelPromotionStatus.VERSION_CONFLICT
    assert conflict.current_projector_version == "v9"

    for status in ("not_found", "rejected"):
        result = SupabaseWorldModelRepository(
            FakeClient(result={"status": status})
        ).promote_projection(command)
        assert result.status is WorldModelPromotionStatus(status)

    with pytest.raises(TypeError):
        SupabaseWorldModelRepository(FakeClient()).promote_projection(object())


def test_constructor_validation():
    with pytest.raises(ValueError):
        SupabaseWorldModelRepository(None)
    with pytest.raises(ValueError):
        SupabaseWorldModelRepository(FakeClient(), lock_timeout_ms=50)
    with pytest.raises(TypeError):
        SupabaseWorldModelRepository(FakeClient(), lock_timeout_ms=True)


def test_malformed_rpc_results_raise_sanitized_error():
    write = make_write()
    # Unknown persist status.
    with pytest.raises(WorldModelPersistenceError):
        SupabaseWorldModelRepository(
            FakeClient(result={"status": "exploded"})
        ).persist(write)
    # Missing promote status.
    command = WorldModelPromotionCommand(
        snapshot_record_id="snap-1",
        scope_decision=write.scope_decision,
        expected_projector_version="v0",
        replacement=write.projection,
    )
    with pytest.raises(WorldModelPersistenceError):
        SupabaseWorldModelRepository(
            FakeClient(result={"nope": True})
        ).promote_projection(command)
    # has_more with no records cannot produce a cursor.
    with pytest.raises(WorldModelPersistenceError):
        SupabaseWorldModelRepository(
            FakeClient(result={"records": [], "has_more": True})
        ).list_snapshots(write.scope, write.projection.entity_id)


def test_record_ids_are_deterministic_for_integral_rebuild():
    """ADR-007 §5 item 10: same write, same record ids, every time --
    a rebuild after dropping projections reproduces the same IDs.
    Different scope or content must not collide."""
    write = make_write()
    snapshot_row, projection_row = rpc_rows(write)
    result = {
        "status": "inserted",
        "snapshot_inserted": True,
        "projection_inserted": True,
        "snapshot": snapshot_row,
        "projection": projection_row,
    }
    payloads = []
    for _ in range(2):
        client = FakeClient(result=result)
        SupabaseWorldModelRepository(client).persist(write)
        payloads.append(client.calls[0][1]["p_write"])
    assert payloads[0]["snapshot_record_id"] == payloads[1]["snapshot_record_id"]
    assert (
        payloads[0]["projection_record_id"]
        == payloads[1]["projection_record_id"]
    )
    assert payloads[0]["snapshot_record_id"] != payloads[0]["projection_record_id"]

    other_scope = FakeClient(result=result)
    SupabaseWorldModelRepository(other_scope).persist(
        make_write(scope_id="user_opaque_02")
    )
    other_payload = other_scope.calls[0][1]["p_write"]
    assert other_payload["snapshot_record_id"] != payloads[0]["snapshot_record_id"]
    assert (
        other_payload["projection_record_id"]
        != payloads[0]["projection_record_id"]
    )
