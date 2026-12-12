"""Unit tests for SupabaseWorldModelRepository.persist RPC mapping.

The real transactional semantics are proven against disposable
PostgreSQL/PostgREST in test_world_model_persist_e2e_postgres.py; here a
fake client proves payload construction, result mapping for every
status, sanitized failures and the explicit not-implemented units.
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
    IntelligenceEvidence,
    IntelligenceObservation,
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
    WorldModelWrite,
    canonical_observation_hash,
)

NOW = datetime(2026, 12, 12, 17, 0, tzinfo=timezone.utc)


def make_write(*, projector_version="v1", scope_id="user_opaque_01",
               scope_class=ScopeClass.USER, attributes=None):
    snapshot = IntelligenceObservation(
        observation_id="radar-a:aircraft-01",
        source_id="radar-a",
        entity_type="aircraft",
        entity_id="aircraft-01",
        observed_at=NOW,
        attributes=attributes or {"speed_mps": 120.5},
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


class FakeClient:
    def __init__(self, result=None, error=None):
        self.result = result
        self.error = error
        self.calls = []

    def rpc(self, name, params):
        return FakeRpc(self, name, params)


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


def test_other_port_methods_are_explicitly_not_implemented():
    adapter = SupabaseWorldModelRepository(FakeClient())
    scope = ScopeReference(scope_class=ScopeClass.USER, scope_id="u1")
    with pytest.raises(NotImplementedError):
        adapter.get_snapshot_by_idempotency_key(scope, "a" * 64)
    with pytest.raises(NotImplementedError):
        adapter.list_snapshots(scope, "entity:" + "a" * 64)
    with pytest.raises(NotImplementedError):
        adapter.get_active_projection(scope, "snap-1")
    with pytest.raises(NotImplementedError):
        adapter.promote_projection(object())


def test_constructor_validation():
    with pytest.raises(ValueError):
        SupabaseWorldModelRepository(None)
    with pytest.raises(ValueError):
        SupabaseWorldModelRepository(FakeClient(), lock_timeout_ms=50)
    with pytest.raises(TypeError):
        SupabaseWorldModelRepository(FakeClient(), lock_timeout_ms=True)
