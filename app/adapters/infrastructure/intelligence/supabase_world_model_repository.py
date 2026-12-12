"""Supabase adapter for World Model persistence (C1, ADR-007).

Only persist() is implemented in this unit, through the
public.world_model_persist RPC so the ADR-004 evidence row, the scoped
snapshot claim, the immutable projection version and the active-version
pointer commit or roll back as one transaction. The remaining port
methods raise NotImplementedError explicitly; they are separate units,
not stubs pretending to work.

Semantics returned by the RPC and mapped here:
- inserted: new claim and projection version; pointer created.
- duplicate: same claim, content and projection version; nothing
  inserted and the pointer is untouched, so a replay never moves the
  active version back. The returned projection record is the one this
  write corresponds to, which may no longer be the active version after
  a later promotion; get_active_projection (future unit) reads the
  pointer.
- reprojected: existing claim, new projection version inserted and
  activated. Ingestion with a new projector version is the deliberate
  act; promotion remains the path for rebuild/backfill.
- idempotency_conflict: same claim key, different content; no records
  are exposed and nothing is overwritten.
- in_progress: bounded lock wait expired against a concurrent claim;
  retry with the same write after retry_after_seconds.

The adapter never creates a public/anon client. Construction with an
injected client is for dependency injection and tests; production
composition must use from_server_admin_client().
"""

from __future__ import annotations

import uuid
from datetime import datetime
from typing import Any

from app.application.ports.world_model_repository import WorldModelRepository
from app.domain.intelligence.contracts import SourceObservationReference
from app.domain.intelligence.source_scope_policy import (
    ScopeReference,
    SourceScopeDecision,
)
from app.domain.intelligence.world_model import WorldModelProjection
from app.domain.intelligence.world_model_repository import (
    EntityId,
    IdempotencyKey,
    RecordId,
    WorldModelPersistResult,
    WorldModelPersistStatus,
    WorldModelProjectionRecord,
    WorldModelPromotionCommand,
    WorldModelPromotionResult,
    WorldModelSnapshotCursor,
    WorldModelSnapshotPage,
    WorldModelSnapshotRecord,
    WorldModelSnapshotView,
    WorldModelWrite,
)


PERSIST_RPC = "world_model_persist"


class WorldModelPersistenceError(RuntimeError):
    """Sanitized persistence failure; never carries credentials or payloads."""


class SupabaseWorldModelRepository(WorldModelRepository):
    """WorldModelRepository.persist over the world_model_persist RPC."""

    def __init__(self, client: Any, *, lock_timeout_ms: int = 2000) -> None:
        if client is None:
            raise ValueError("Supabase server admin client is required")
        if isinstance(lock_timeout_ms, bool) or not isinstance(
            lock_timeout_ms, int
        ):
            raise TypeError("lock_timeout_ms must be an integer")
        if not 100 <= lock_timeout_ms <= 10000:
            raise ValueError("lock_timeout_ms must be between 100 and 10000")
        self._client = client
        self._lock_timeout_ms = lock_timeout_ms

    @classmethod
    def from_server_admin_client(
        cls, *, lock_timeout_ms: int = 2000
    ) -> "SupabaseWorldModelRepository":
        """Build only from the existing service-role-only server factory."""
        try:
            from app.adapters.infrastructure.supabase_client import (
                get_supabase_admin_client,
            )

            client = get_supabase_admin_client()
        except Exception:
            raise RuntimeError(
                "Supabase server admin client is unavailable"
            ) from None
        if client is None:
            raise RuntimeError("Supabase server admin client is unavailable")
        return cls(client, lock_timeout_ms=lock_timeout_ms)

    def persist(self, write: WorldModelWrite) -> WorldModelPersistResult:
        """Atomically persist one source snapshot and one projection version."""
        if not isinstance(write, WorldModelWrite):
            raise TypeError("write must be a WorldModelWrite")
        try:
            response = self._client.rpc(
                PERSIST_RPC, {"p_write": self._write_payload(write)}
            ).execute()
        except Exception:
            raise WorldModelPersistenceError(
                "world model persist RPC failed"
            ) from None
        data = getattr(response, "data", None)
        if isinstance(data, list):
            data = data[0] if data else None
        if not isinstance(data, dict) or "status" not in data:
            raise WorldModelPersistenceError(
                "world model persist RPC returned an invalid result"
            )
        return self._result_from_rpc(data)

    # -- not yet implemented units -------------------------------------
    # Explicit refusal instead of fake behaviour; each lands as its own
    # reviewed unit on top of the approved schema.

    def get_snapshot_by_idempotency_key(
        self,
        scope: ScopeReference,
        idempotency_key: IdempotencyKey,
    ) -> WorldModelSnapshotView | None:
        raise NotImplementedError(
            "get_snapshot_by_idempotency_key is a separate C1 unit"
        )

    def list_snapshots(
        self,
        scope: ScopeReference,
        entity_id: EntityId,
        *,
        cursor: WorldModelSnapshotCursor | None = None,
        limit: int = 100,
    ) -> WorldModelSnapshotPage:
        raise NotImplementedError("list_snapshots is a separate C1 unit")

    def get_active_projection(
        self,
        scope: ScopeReference,
        snapshot_record_id: RecordId,
    ) -> WorldModelProjectionRecord | None:
        raise NotImplementedError(
            "get_active_projection is a separate C1 unit"
        )

    def promote_projection(
        self,
        command: WorldModelPromotionCommand,
    ) -> WorldModelPromotionResult:
        raise NotImplementedError("promote_projection is a separate C1 unit")

    # -- mapping --------------------------------------------------------

    def _write_payload(self, write: WorldModelWrite) -> dict[str, Any]:
        snapshot = write.source_snapshot
        projection = write.projection
        scope = write.scope
        return {
            "lock_timeout_ms": self._lock_timeout_ms,
            "snapshot_record_id": str(uuid.uuid4()),
            "projection_record_id": str(uuid.uuid4()),
            "scope_class": scope.scope_class.value,
            "scope_id": scope.scope_id,
            "idempotency_key": write.idempotency_key,
            "content_hash": write.source_snapshot_hash,
            "observation_id": snapshot.observation_id,
            "source_id": snapshot.source_id,
            "entity_type": snapshot.entity_type,
            "provider_entity_id": snapshot.entity_id,
            "observed_at": snapshot.observed_at.isoformat(),
            "evidence_payload": snapshot.model_dump(mode="json"),
            "scope_decision": write.scope_decision.model_dump(mode="json"),
            "entity_id": projection.entity_id,
            "identity_id": projection.identity_id,
            "identity_namespace": projection.identity_namespace,
            "identity_key_digest": projection.identity_key_digest,
            "identity_kind": projection.identity_kind,
            "identity_method": projection.identity_method,
            "identity_version": projection.identity_version,
            "projector_id": projection.projector_id,
            "projector_version": projection.projector_version,
            "projection_idempotency_key": write.projection_idempotency_key,
        }

    def _result_from_rpc(self, data: dict[str, Any]) -> WorldModelPersistResult:
        status = WorldModelPersistStatus(data["status"])
        if status is WorldModelPersistStatus.IN_PROGRESS:
            return WorldModelPersistResult(
                status=status,
                retry_after_seconds=int(data["retry_after_seconds"]),
            )
        if status is WorldModelPersistStatus.IDEMPOTENCY_CONFLICT:
            return WorldModelPersistResult(status=status)
        try:
            snapshot_record = self._snapshot_record(data["snapshot"])
            projection_record = self._projection_record(data["projection"])
        except Exception:
            raise WorldModelPersistenceError(
                "world model persist RPC returned incompatible records"
            ) from None
        return WorldModelPersistResult(
            status=status,
            snapshot_record=snapshot_record,
            projection_record=projection_record,
            snapshot_inserted=bool(data["snapshot_inserted"]),
            projection_inserted=bool(data["projection_inserted"]),
        )

    @staticmethod
    def _snapshot_record(row: dict[str, Any]) -> WorldModelSnapshotRecord:
        return WorldModelSnapshotRecord(
            record_id=row["record_id"],
            scope=ScopeReference(
                scope_class=row["scope_class"], scope_id=row["scope_id"]
            ),
            source_reference=SourceObservationReference(
                source_id=row["source_id"],
                entity_type=row["entity_type"],
                entity_id=row["provider_entity_id"],
                observed_at=_parse_timestamp(row["observed_at"]),
                content_hash=row["content_hash"],
            ),
            scope_decision=SourceScopeDecision.model_validate(
                row["scope_decision"]
            ),
            idempotency_key=row["idempotency_key"],
            content_hash=row["content_hash"],
            recorded_at=_parse_timestamp(row["recorded_at"]),
            record_version=int(row["record_version"]),
        )

    @staticmethod
    def _projection_record(row: dict[str, Any]) -> WorldModelProjectionRecord:
        return WorldModelProjectionRecord(
            record_id=row["record_id"],
            snapshot_record_id=row["snapshot_record_id"],
            scope_decision=SourceScopeDecision.model_validate(
                row["scope_decision"]
            ),
            projection=WorldModelProjection(
                scope_id=row["scope_id"],
                entity_id=row["entity_id"],
                identity_id=row["identity_id"],
                identity_namespace=row["identity_namespace"],
                identity_key_digest=row["identity_key_digest"],
                identity_kind=row["identity_kind"],
                identity_method=row["identity_method"],
                identity_version=row["identity_version"],
                source_id=row["source_id"],
                entity_type=row["entity_type"],
                provider_entity_id=row["provider_entity_id"],
                observed_at=_parse_timestamp(row["observed_at"]),
                snapshot_content_hash=row["snapshot_content_hash"],
                projector_id=row["projector_id"],
                projector_version=row["projector_version"],
                idempotency_key=row["projection_idempotency_key"],
            ),
            recorded_at=_parse_timestamp(row["recorded_at"]),
            record_version=int(row["record_version"]),
        )


def _parse_timestamp(value: Any) -> datetime:
    if isinstance(value, datetime):
        return value
    return datetime.fromisoformat(str(value).replace("Z", "+00:00"))
