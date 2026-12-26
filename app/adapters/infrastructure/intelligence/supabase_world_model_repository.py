"""Supabase adapter for World Model persistence (C1, ADR-007).

persist() goes through the public.world_model_persist RPC so the ADR-004
evidence row, the scoped snapshot claim, the immutable projection
version and the active-version pointer commit or roll back as one
transaction. Reads use scoped PostgREST selects (exact scope_class +
scope_id on every query; the pointer table carries no scope, so active
projection reads join through the snapshot claim). list_snapshots and
promote_projection go through their own RPCs: keyset pagination over
active views, and compare-and-swap promotion that reloads the snapshot
in the exact scope and verifies the replacement describes it before
moving only the pointer.

Snapshot views expose the producer-declared ADR-007 confidence
profile read back from the evidence payload JSONB (validated against
the natural key and semantic hash); legacy payloads expose None.

Semantics returned by the persist RPC and mapped here:
- inserted: new claim and projection version; pointer created.
- duplicate: same claim, content and projection version; nothing
  inserted and the pointer is untouched, so a replay never moves the
  active version back. The returned projection record is the one this
  write corresponds to, which may no longer be the active version after
  a later promotion; get_active_projection reads the pointer.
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

import json
import uuid
from datetime import datetime, timezone
from typing import Any

from app.application.ports.world_model_repository import WorldModelRepository
from app.domain.intelligence.contracts import (
    IntelligenceObservation,
    ObservationConfidenceProfile,
    SourceObservationReference,
    semantic_observation_hash,
)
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
    WorldModelPromotionStatus,
    WorldModelSnapshotCursor,
    WorldModelSnapshotPage,
    WorldModelSnapshotRecord,
    WorldModelSnapshotView,
    WorldModelWrite,
)


PERSIST_RPC = "world_model_persist"
LIST_RPC = "world_model_list_snapshots"
PROMOTE_RPC = "world_model_promote_projection"
SNAPSHOTS_TABLE = "world_model_snapshots"
PROJECTIONS_TABLE = "world_model_projections"
ACTIVE_TABLE = "world_model_active_projections"
EVIDENCE_TABLE = "intelligence_observation_snapshots"

# Record ids are deterministic (UUIDv5 over the scoped idempotency
# keys), never random: ADR-007 acceptance item 10 requires an integral
# replay of the ADR-004 evidence to rebuild the same projection with
# the same IDs after projections/pointers are dropped. Rows written
# before this derivation keep their stored ids; duplicate replays
# return the stored row, so nothing already persisted changes.
_RECORD_ID_NAMESPACE = uuid.UUID("6f1c2a4e-9b3d-4e57-8a1f-2c5d7e9b0a34")


def _deterministic_record_id(kind: str, *parts: str) -> str:
    name = json.dumps(
        [kind, *parts], ensure_ascii=False, separators=(",", ":")
    )
    return str(uuid.uuid5(_RECORD_ID_NAMESPACE, name))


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

    def get_snapshot_by_idempotency_key(
        self,
        scope: ScopeReference,
        idempotency_key: IdempotencyKey,
    ) -> WorldModelSnapshotView | None:
        """Read a source snapshot and its active projection in the exact scope."""
        rows = self._select(
            SNAPSHOTS_TABLE,
            {
                "scope_class": scope.scope_class.value,
                "scope_id": scope.scope_id,
                "idempotency_key": idempotency_key,
            },
        )
        if not rows:
            return None
        snapshot_record = self._snapshot_record(rows[0])
        active = self.get_active_projection(scope, snapshot_record.record_id)
        if active is None:
            # persist() always creates the pointer with the claim; a
            # claim without one is an invariant violation, not a miss.
            raise WorldModelPersistenceError(
                "world model snapshot claim has no active projection"
            )
        confidence = self._confidence_by_reference(
            [snapshot_record.source_reference],
            record_ids=[snapshot_record.record_id],
        ).get(snapshot_record.record_id)
        return WorldModelSnapshotView(
            snapshot=snapshot_record,
            active_projection=active,
            confidence=confidence,
        )

    def list_snapshots(
        self,
        scope: ScopeReference,
        entity_id: EntityId,
        *,
        cursor: WorldModelSnapshotCursor | None = None,
        limit: int = 100,
    ) -> WorldModelSnapshotPage:
        """Read active projection views using stable scoped keyset pagination."""
        if isinstance(limit, bool) or not isinstance(limit, int):
            raise TypeError("limit must be an integer")
        if not 1 <= limit <= 500:
            raise ValueError("limit must be between 1 and 500")
        data = self._rpc(
            LIST_RPC,
            {
                "p_scope_class": scope.scope_class.value,
                "p_scope_id": scope.scope_id,
                "p_entity_id": entity_id,
                "p_cursor_observed_at": (
                    cursor.observed_at.isoformat() if cursor else None
                ),
                "p_cursor_record_id": cursor.record_id if cursor else None,
                "p_limit": limit,
            },
        )
        try:
            pairs = [
                (
                    self._snapshot_record(item["snapshot"]),
                    self._projection_record(item["projection"]),
                )
                for item in data["records"]
            ]
            has_more = bool(data["has_more"])
        except Exception:
            raise WorldModelPersistenceError(
                "world model list RPC returned incompatible records"
            ) from None
        confidence = self._confidence_by_reference(
            [snapshot.source_reference for snapshot, _ in pairs],
            record_ids=[snapshot.record_id for snapshot, _ in pairs],
        )
        records = tuple(
            WorldModelSnapshotView(
                snapshot=snapshot,
                active_projection=projection,
                confidence=confidence.get(snapshot.record_id),
            )
            for snapshot, projection in pairs
        )
        if has_more and not records:
            # A page claiming more results but carrying none cannot
            # produce a cursor; that is a malformed RPC result, not an
            # empty final page.
            raise WorldModelPersistenceError(
                "world model list RPC returned an invalid result"
            )
        next_cursor = None
        if has_more and records:
            last = records[-1]
            next_cursor = WorldModelSnapshotCursor(
                observed_at=last.active_projection.projection.observed_at,
                record_id=last.snapshot.record_id,
            )
        return WorldModelSnapshotPage(
            scope=scope,
            entity_id=entity_id,
            records=records,
            next_cursor=next_cursor,
            has_more=has_more,
        )

    def get_active_projection(
        self,
        scope: ScopeReference,
        snapshot_record_id: RecordId,
    ) -> WorldModelProjectionRecord | None:
        """Read one snapshot's active projector version inside the exact scope."""
        claims = self._select(
            SNAPSHOTS_TABLE,
            {
                "record_id": snapshot_record_id,
                "scope_class": scope.scope_class.value,
                "scope_id": scope.scope_id,
            },
        )
        if not claims:
            return None
        pointers = self._select(
            ACTIVE_TABLE, {"snapshot_record_id": snapshot_record_id}
        )
        if not pointers:
            return None
        rows = self._select(
            PROJECTIONS_TABLE,
            {
                "record_id": pointers[0]["projection_record_id"],
                "snapshot_record_id": snapshot_record_id,
                "scope_class": scope.scope_class.value,
                "scope_id": scope.scope_id,
            },
        )
        if not rows:
            raise WorldModelPersistenceError(
                "world model active pointer references a missing projection"
            )
        return self._projection_record(rows[0])

    def promote_projection(
        self,
        command: WorldModelPromotionCommand,
    ) -> WorldModelPromotionResult:
        """CAS one snapshot's active projector version; preserve prior versions."""
        if not isinstance(command, WorldModelPromotionCommand):
            raise TypeError("command must be a WorldModelPromotionCommand")
        data = self._rpc(
            PROMOTE_RPC, {"p_command": self._promotion_payload(command)}
        )
        try:
            status = WorldModelPromotionStatus(data["status"])
        except Exception:
            raise WorldModelPersistenceError(
                "world model promote RPC returned an invalid result"
            ) from None
        if status is WorldModelPromotionStatus.PROMOTED:
            try:
                record = self._projection_record(data["projection"])
            except Exception:
                raise WorldModelPersistenceError(
                    "world model promote RPC returned an incompatible record"
                ) from None
            return WorldModelPromotionResult(
                status=status,
                current_projector_version=record.projection.projector_version,
                active_projection=record,
            )
        if status is WorldModelPromotionStatus.VERSION_CONFLICT:
            current = data.get("current_projector_version")
            if not current:
                # Pointer missing while caller expected a version: the
                # claim/pointer invariant is broken, not a normal CAS
                # conflict the domain can represent.
                raise WorldModelPersistenceError(
                    "world model snapshot claim has no active projection"
                )
            return WorldModelPromotionResult(
                status=status, current_projector_version=current
            )
        return WorldModelPromotionResult(status=status)

    def _confidence_by_reference(
        self,
        references: list[SourceObservationReference],
        *,
        record_ids: list[str] | None = None,
    ) -> dict[str, ObservationConfidenceProfile | None]:
        """Read declared confidence profiles from the evidence payloads.

        The profile lives only in the ADR-004 evidence payload JSONB
        (no copy in claim/projection rows, no DDL). References come
        from scope-authorized claims; each returned payload is fully
        validated against its natural key and semantic hash before
        its profile is exposed, so a mismatched or corrupted payload
        fails closed instead of attaching another snapshot's scores.
        Legacy payloads without a profile map to None (unknown).
        """
        if not references:
            return {}
        ids = record_ids or [ref.content_hash for ref in references]
        by_hash: dict[str, list[tuple[str, SourceObservationReference]]] = {}
        for record_id, ref in zip(ids, references):
            by_hash.setdefault(ref.content_hash, []).append((record_id, ref))
        # Chunk the IN list: a full page is 500 hashes and PostgREST
        # carries them in the query string.
        hashes = sorted(by_hash)
        data: list[Any] = []
        for start in range(0, len(hashes), 50):
            try:
                query = (
                    self._client.table(EVIDENCE_TABLE)
                    .select(
                        "source_id,entity_type,entity_id,observed_at,"
                        "content_hash,payload"
                    )
                    .in_("content_hash", hashes[start : start + 50])
                )
                response = query.execute()
            except Exception:
                raise WorldModelPersistenceError(
                    "world model confidence read failed"
                ) from None
            chunk = getattr(response, "data", None)
            if not isinstance(chunk, list):
                raise WorldModelPersistenceError(
                    "world model confidence read returned an invalid result"
                )
            data.extend(chunk)
        result: dict[str, ObservationConfidenceProfile | None] = {}
        for row in data:
            if not isinstance(row, dict):
                raise WorldModelPersistenceError(
                    "world model confidence read returned an invalid row"
                )
            entries = by_hash.get(row.get("content_hash"))
            if not entries:
                continue
            reference = entries[0][1]
            try:
                observation = IntelligenceObservation.model_validate(
                    row["payload"]
                )
            except Exception:
                raise WorldModelPersistenceError(
                    "stored observation payload is invalid"
                ) from None
            if (
                observation.source_id != reference.source_id
                or observation.entity_type != reference.entity_type
                or observation.entity_id != reference.entity_id
                or observation.observed_at.astimezone(timezone.utc)
                != reference.observed_at
                or semantic_observation_hash(observation)
                != reference.content_hash
            ):
                raise WorldModelPersistenceError(
                    "stored observation is incompatible with the reference"
                )
            for record_id, _ in entries:
                result[record_id] = observation.confidence
        if len(result) != len(ids):
            # The claim FK guarantees the evidence row exists; a
            # missing row is an invariant violation, not a legacy
            # snapshot (those return a payload without a profile).
            raise WorldModelPersistenceError(
                "world model snapshot claim has no evidence payload"
            )
        return result

    # -- transport helpers ----------------------------------------------

    def _rpc(self, name: str, params: dict[str, Any]) -> dict[str, Any]:
        try:
            response = self._client.rpc(name, params).execute()
        except Exception:
            raise WorldModelPersistenceError(
                f"world model {name} RPC failed"
            ) from None
        data = getattr(response, "data", None)
        if isinstance(data, list):
            data = data[0] if data else None
        if not isinstance(data, dict):
            raise WorldModelPersistenceError(
                f"world model {name} RPC returned an invalid result"
            )
        return data

    def _select(
        self, table: str, filters: dict[str, Any]
    ) -> list[dict[str, Any]]:
        try:
            query = self._client.table(table).select("*")
            for column, value in filters.items():
                query = query.eq(column, value)
            response = query.execute()
        except Exception:
            raise WorldModelPersistenceError(
                f"world model read from {table} failed"
            ) from None
        data = getattr(response, "data", None)
        if not isinstance(data, list):
            raise WorldModelPersistenceError(
                f"world model read from {table} returned an invalid result"
            )
        return data

    def _promotion_payload(
        self, command: WorldModelPromotionCommand
    ) -> dict[str, Any]:
        projection = command.replacement
        decision = command.scope_decision
        scope = decision.scope
        return {
            "projection_record_id": _deterministic_record_id(
                "projection",
                scope.scope_class.value,
                scope.scope_id,
                projection.idempotency_key,
            ),
            "snapshot_record_id": command.snapshot_record_id,
            "scope_class": scope.scope_class.value,
            "scope_id": scope.scope_id,
            "expected_projector_version": command.expected_projector_version,
            "scope_decision": decision.model_dump(mode="json"),
            "shared_identity_namespaces": list(
                decision.shared_identity_namespaces
            ),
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
            "observed_at": projection.observed_at.isoformat(),
            "snapshot_content_hash": projection.snapshot_content_hash,
            "projector_id": projection.projector_id,
            "projector_version": projection.projector_version,
            "projection_idempotency_key": projection.idempotency_key,
        }

    # -- mapping --------------------------------------------------------

    def _write_payload(self, write: WorldModelWrite) -> dict[str, Any]:
        snapshot = write.source_snapshot
        projection = write.projection
        scope = write.scope
        return {
            "lock_timeout_ms": self._lock_timeout_ms,
            "snapshot_record_id": _deterministic_record_id(
                "snapshot",
                scope.scope_class.value,
                scope.scope_id,
                write.idempotency_key,
            ),
            "projection_record_id": _deterministic_record_id(
                "projection",
                scope.scope_class.value,
                scope.scope_id,
                write.projection_idempotency_key,
            ),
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
        try:
            status = WorldModelPersistStatus(data["status"])
        except Exception:
            raise WorldModelPersistenceError(
                "world model persist RPC returned an invalid result"
            ) from None
        if status is WorldModelPersistStatus.IN_PROGRESS:
            try:
                retry_after = int(data["retry_after_seconds"])
            except Exception:
                raise WorldModelPersistenceError(
                    "world model persist RPC returned an invalid result"
                ) from None
            return WorldModelPersistResult(
                status=status,
                retry_after_seconds=retry_after,
            )
        if status is WorldModelPersistStatus.IDEMPOTENCY_CONFLICT:
            return WorldModelPersistResult(status=status)
        try:
            snapshot_record = self._snapshot_record(data["snapshot"])
            projection_record = self._projection_record(data["projection"])
            return WorldModelPersistResult(
                status=status,
                snapshot_record=snapshot_record,
                projection_record=projection_record,
                snapshot_inserted=bool(data["snapshot_inserted"]),
                projection_inserted=bool(data["projection_inserted"]),
            )
        except WorldModelPersistenceError:
            raise
        except Exception:
            raise WorldModelPersistenceError(
                "world model persist RPC returned incompatible records"
            ) from None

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
