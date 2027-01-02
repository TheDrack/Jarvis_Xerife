"""Application port for durable, scope-isolated World Model persistence."""

from __future__ import annotations

from typing import Protocol

from app.domain.intelligence.source_scope_policy import ScopeReference
from app.domain.intelligence.world_model_repository import (
    EntityId,
    IdempotencyKey,
    RecordId,
    WorldModelPersistResult,
    WorldModelPromotionCommand,
    WorldModelPromotionResult,
    WorldModelProjectionRecord,
    WorldModelSnapshotCursor,
    WorldModelSnapshotPage,
    WorldModelSnapshotView,
    WorldModelWrite,
)


class WorldModelRepository(Protocol):
    """Append-only source snapshots with independently versioned projections.

    The persist operation atomically claims the scoped source-event key, stores
    the immutable source snapshot if new, and stores the projector-version record.
    The same key and semantic content return DUPLICATE; the same key with
    different content returns IDEMPOTENCY_CONFLICT without overwriting evidence.
    A bounded wait on an in-flight claim returns IN_PROGRESS with
    retry_after_seconds; callers retry with the same key.

    Source idempotency claims are retained for at least the source snapshot's
    retention period and the maximum queue replay horizon. Projection versions
    are immutable. Promotion changes only the active-version pointer using
    compare-and-swap against one snapshot record. No delete or in-place source
    snapshot update operation is part of this port. Promotion implementations
    reload the referenced snapshot in the exact scope and verify source,
    provider entity, observed_at, semantic content hash and identity namespace
    authorization before storing a replacement projection version.
    """

    def persist(self, write: WorldModelWrite) -> WorldModelPersistResult:
        """Atomically persist one source snapshot and one projection version."""
        ...

    def get_snapshot_by_idempotency_key(
        self,
        scope: ScopeReference,
        idempotency_key: IdempotencyKey,
    ) -> WorldModelSnapshotView | None:
        """Read a source snapshot and its active projection in the exact scope."""
        ...

    def list_snapshots(
        self,
        scope: ScopeReference,
        entity_id: EntityId,
        *,
        cursor: WorldModelSnapshotCursor | None = None,
        limit: int = 100,
    ) -> WorldModelSnapshotPage:
        """Read active projection views using stable scoped keyset pagination."""
        ...

    def get_active_projection(
        self,
        scope: ScopeReference,
        snapshot_record_id: RecordId,
    ) -> WorldModelProjectionRecord | None:
        """Read one snapshot's active projector version inside the exact scope."""
        ...

    def promote_projection(
        self,
        command: WorldModelPromotionCommand,
    ) -> WorldModelPromotionResult:
        """CAS one snapshot's active projector version; preserve prior versions."""
        ...
