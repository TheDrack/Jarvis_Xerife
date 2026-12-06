"""Application port for durable, scope-isolated World Model persistence."""

from __future__ import annotations

from typing import Protocol

from app.domain.intelligence.source_scope_policy import ScopeReference
from app.domain.intelligence.world_model import WorldModelProjection
from app.domain.intelligence.world_model_repository import (
  EntityId,
  IdempotencyKey,
    WorldModelAppendResult,
    WorldModelPromotionCommand,
    WorldModelPromotionResult,
    WorldModelSnapshotCursor,
    WorldModelSnapshotPage,
    WorldModelSnapshotRecord,
    WorldModelWrite,
)


class WorldModelRepository(Protocol):
    """Append-only snapshot repository with scoped replay and CAS promotion.

    Implementations must atomically persist the source snapshot and projection.
    Idempotency is unique within the exact (scope_class, scope_id) pair:
    identical retries return DUPLICATE; reuse of a key with different content
    returns IDEMPOTENCY_CONFLICT and never overwrites the original snapshot.

    Snapshot reads always require a typed ScopeReference and use stable
    (observed_at, record_id) keyset pagination. Projection promotion is a
    compare-and-swap of the active-version pointer only; prior snapshots and
    projection versions remain immutable. No delete or in-place snapshot update
    operation is part of this port.
    """

    def append_snapshot(self, write: WorldModelWrite) -> WorldModelAppendResult:
        """Atomically append source evidence and its policy-bound projection."""
        ...

    def get_snapshot_by_idempotency_key(
        self,
        scope: ScopeReference,
        idempotency_key: IdempotencyKey,
    ) -> WorldModelSnapshotRecord | None:
        """Retrieve one record inside the exact typed scope."""
        ...

    def list_snapshots(
        self,
        scope: ScopeReference,
        entity_id: EntityId,
        *,
        cursor: WorldModelSnapshotCursor | None = None,
        limit: int = 100,
    ) -> WorldModelSnapshotPage:
        """Read an entity's immutable snapshots in deterministic keyset order."""
        ...

    def get_active_projection(
        self,
        scope: ScopeReference,
        entity_id: EntityId,
    ) -> WorldModelProjection | None:
        """Read the active projection for one entity inside the exact scope."""
        ...

    def promote_projection(
        self,
        command: WorldModelPromotionCommand,
    ) -> WorldModelPromotionResult:
        """CAS the active projector version without mutating stored snapshots."""
        ...
