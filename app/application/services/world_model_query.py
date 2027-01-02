"""Scoped, read-only World Model query service (C1, ADR-007 section 11.7).

This is the first consumer of the WorldModelRepository read port. It is
an internal application service, deliberately not an HTTP route: no new
public surface is created, and composition uses only the existing
server-admin (service-role) adapters.

Authorization comes from the principal, never from the scope. The caller
must present a TrustedScopeContext issued by an authenticated server
boundary; the scope inside it is only the exact filter applied to the
repository port. A bare ScopeReference, a missing context, an expired
or not-yet-valid context, or a principal with no source grant fails
closed before any repository or history read, so an unauthorized caller
learns nothing -- not even whether a record exists.

Each returned record joins the active projection to its provenance: the
immutable source reference, the scope decision that authorized the
snapshot, the content hash, and the evidence and confidence profile of
the exact ADR-004 observation the snapshot references. Confidence is
exposed exactly as declared by the producer; an absent profile stays
null and unknown dimensions stay null (ADR-007 section 2.3). A claim
whose evidence row is missing or does not hash to the referenced
content is an integrity violation and fails closed instead of returning
a provenance-less projection.
"""

from __future__ import annotations

import re
from datetime import datetime, timezone

from pydantic import BaseModel, ConfigDict, StrictBool, model_validator

from app.application.ports.intelligence_history_repository import (
    IntelligenceHistoryRepository,
)
from app.application.ports.world_model_repository import WorldModelRepository
from app.domain.intelligence.contracts import (
    IntelligenceEvidence,
    ObservationConfidenceProfile,
    SourceObservationReference,
    semantic_observation_hash,
)
from app.domain.intelligence.source_scope_policy import (
    ScopeReference,
    SourceScopeDecision,
    TrustedScopeContext,
)
from app.domain.intelligence.world_model_repository import (
    EntityId,
    IdempotencyKey,
    RecordId,
    WorldModelProjectionRecord,
    WorldModelSnapshotCursor,
    WorldModelSnapshotView,
)


_ENTITY_ID_PATTERN = re.compile(r"^entity:[0-9a-f]{64}$")
_IDEMPOTENCY_KEY_PATTERN = re.compile(r"^[0-9a-f]{64}$")


class WorldModelQueryNotAuthorized(PermissionError):
    """The principal may not read the World Model; nothing was read."""


class WorldModelQueryIntegrityError(RuntimeError):
    """Stored records violate scope or provenance invariants; fail closed."""


class WorldModelProvenance(BaseModel):
    """Provenance of one active projection, joined from its evidence row."""

    model_config = ConfigDict(frozen=True, extra="forbid")

    source_reference: SourceObservationReference
    scope_decision: SourceScopeDecision
    content_hash: IdempotencyKey
    evidence: tuple[IntelligenceEvidence, ...]
    confidence: ObservationConfidenceProfile | None = None

    @model_validator(mode="after")
    def validate_provenance_binding(self) -> "WorldModelProvenance":
        if self.source_reference.content_hash != self.content_hash:
            raise ValueError("provenance hash does not match the source reference")
        if self.scope_decision.source_id != self.source_reference.source_id:
            raise ValueError("scope decision does not describe the source")
        if not self.evidence:
            raise ValueError("provenance requires at least one evidence reference")
        return self


class WorldModelScopedProjection(BaseModel):
    """One active projection with provenance, inside exactly one scope."""

    model_config = ConfigDict(frozen=True, extra="forbid")

    scope: ScopeReference
    snapshot_record_id: RecordId
    snapshot_recorded_at: datetime
    active_projection: WorldModelProjectionRecord
    provenance: WorldModelProvenance

    @model_validator(mode="after")
    def validate_scope_binding(self) -> "WorldModelScopedProjection":
        projection = self.active_projection.projection
        reference = self.provenance.source_reference
        decision = self.provenance.scope_decision
        if (
            self.active_projection.snapshot_record_id != self.snapshot_record_id
            or self.active_projection.scope != self.scope
            or decision.scope != self.scope
        ):
            raise ValueError("scoped projection must stay inside its scope")
        if (
            projection.source_id != reference.source_id
            or projection.entity_type != reference.entity_type
            or projection.provider_entity_id != reference.entity_id
            or projection.observed_at != reference.observed_at
            or projection.snapshot_content_hash != self.provenance.content_hash
        ):
            raise ValueError("active projection does not describe its provenance")
        return self


class WorldModelScopedPage(BaseModel):
    """One page of scoped projections for a single canonical entity.

    Records are additionally filtered to the principal's authorized
    sources, so a page may hold fewer records than the repository page
    (even zero) while has_more/next_cursor still describe the repository
    keyset position; callers keep paging with next_cursor.
    """

    model_config = ConfigDict(frozen=True, extra="forbid")

    scope: ScopeReference
    entity_id: EntityId
    records: tuple[WorldModelScopedProjection, ...]
    next_cursor: WorldModelSnapshotCursor | None
    has_more: StrictBool

    @model_validator(mode="after")
    def validate_page(self) -> "WorldModelScopedPage":
        for record in self.records:
            if record.scope != self.scope:
                raise ValueError("scoped page cannot contain another scope")
            if record.active_projection.projection.entity_id != self.entity_id:
                raise ValueError("scoped page cannot contain another entity")
        if self.has_more and self.next_cursor is None:
            raise ValueError("scoped page with more records requires a cursor")
        if not self.has_more and self.next_cursor is not None:
            raise ValueError("final scoped page cannot expose a cursor")
        return self


class WorldModelQueryService:
    """Read-only scoped queries over the World Model repository port."""

    def __init__(
        self,
        *,
        repository: WorldModelRepository,
        history: IntelligenceHistoryRepository,
        expected_policy_id: str | None = None,
        expected_policy_version: str | None = None,
    ) -> None:
        if repository is None or history is None:
            raise ValueError("repository and history are required")
        if (expected_policy_id is None) != (expected_policy_version is None):
            raise ValueError(
                "expected_policy_id and expected_policy_version "
                "must be configured together"
            )
        if expected_policy_id is not None and (
            not expected_policy_id.strip() or not expected_policy_version.strip()
        ):
            raise ValueError("expected policy binding must not be blank")
        self._repository = repository
        self._history = history
        # When configured, principals issued under another (e.g. revoked
        # or superseded) policy version fail closed, mirroring the
        # SourceScopePolicy context check on the write side.
        self._expected_policy_id = (
            expected_policy_id.strip() if expected_policy_id else None
        )
        self._expected_policy_version = (
            expected_policy_version.strip() if expected_policy_version else None
        )

    def get_by_idempotency_key(
        self,
        context: TrustedScopeContext,
        idempotency_key: str,
        *,
        now: datetime,
    ) -> WorldModelScopedProjection | None:
        """Return one snapshot's active projection plus provenance.

        Returns None when the key does not exist in the principal's
        scope or names a source the principal is not granted, so the
        two cases are indistinguishable to the caller.
        """
        scope = self._authorize(context, now)
        if not isinstance(idempotency_key, str) or not _IDEMPOTENCY_KEY_PATTERN.fullmatch(
            idempotency_key
        ):
            raise ValueError("idempotency_key must be a lowercase SHA-256 digest")
        view = self._repository.get_snapshot_by_idempotency_key(
            scope, idempotency_key
        )
        if view is None:
            return None
        self._require_view_scope(view, scope)
        if view.snapshot.source_reference.source_id not in context.authorized_source_ids:
            return None
        return self._scoped_projection(view)

    def list_entity_projections(
        self,
        context: TrustedScopeContext,
        entity_id: str,
        *,
        now: datetime,
        cursor: WorldModelSnapshotCursor | None = None,
        limit: int = 100,
    ) -> WorldModelScopedPage:
        """List active projections of one entity inside the principal's scope."""
        scope = self._authorize(context, now)
        if not isinstance(entity_id, str) or not _ENTITY_ID_PATTERN.fullmatch(
            entity_id
        ):
            raise ValueError("entity_id must be a canonical entity identifier")
        if isinstance(limit, bool) or not isinstance(limit, int):
            raise TypeError("limit must be an integer")
        if not 1 <= limit <= 500:
            raise ValueError("limit must be between 1 and 500")
        if cursor is not None and not isinstance(cursor, WorldModelSnapshotCursor):
            raise TypeError("cursor must be a WorldModelSnapshotCursor")
        page = self._repository.list_snapshots(
            scope, entity_id, cursor=cursor, limit=limit
        )
        if page.scope != scope or page.entity_id != entity_id:
            raise WorldModelQueryIntegrityError(
                "world model repository returned a page for another scope or entity"
            )
        records = []
        for view in page.records:
            self._require_view_scope(view, scope)
            if (
                view.snapshot.source_reference.source_id
                not in context.authorized_source_ids
            ):
                continue
            records.append(self._scoped_projection(view))
        return WorldModelScopedPage(
            scope=scope,
            entity_id=entity_id,
            records=tuple(records),
            next_cursor=page.next_cursor,
            has_more=page.has_more,
        )

    # -- authorization ---------------------------------------------------

    def _authorize(
        self, context: TrustedScopeContext, now: datetime
    ) -> ScopeReference:
        """Validate the principal before any read; scope is only a filter."""
        if not isinstance(context, TrustedScopeContext):
            raise WorldModelQueryNotAuthorized(
                "world model query requires an authenticated internal principal"
            )
        if self._expected_policy_id is not None and (
            context.policy_id != self._expected_policy_id
            or context.policy_version != self._expected_policy_version
        ):
            raise WorldModelQueryNotAuthorized(
                "world model query principal was issued under another policy"
            )
        if (
            not isinstance(now, datetime)
            or now.tzinfo is None
            or now.utcoffset() is None
        ):
            raise ValueError("now must be timezone-aware")
        instant = now.astimezone(timezone.utc)
        if instant < context.issued_at.astimezone(timezone.utc):
            raise WorldModelQueryNotAuthorized(
                "world model query principal is not yet valid"
            )
        if instant >= context.expires_at.astimezone(timezone.utc):
            raise WorldModelQueryNotAuthorized(
                "world model query principal has expired"
            )
        if not context.authorized_source_ids:
            raise WorldModelQueryNotAuthorized(
                "world model query principal has no source grant"
            )
        return context.scope

    # -- provenance join ---------------------------------------------------

    @staticmethod
    def _require_view_scope(
        view: WorldModelSnapshotView, scope: ScopeReference
    ) -> None:
        # The port is scope-exact; a record from another scope means the
        # adapter broke isolation. Fail closed instead of filtering the
        # leak away silently.
        if view.snapshot.scope != scope or view.active_projection.scope != scope:
            raise WorldModelQueryIntegrityError(
                "world model repository returned a record from another scope"
            )

    def _scoped_projection(
        self, view: WorldModelSnapshotView
    ) -> WorldModelScopedProjection:
        snapshot = view.snapshot
        reference = snapshot.source_reference
        observation = self._history.get_observation(reference)
        if observation is None:
            raise WorldModelQueryIntegrityError(
                "world model snapshot references missing evidence"
            )
        if (
            observation.source_id != reference.source_id
            or observation.entity_type != reference.entity_type
            or observation.entity_id != reference.entity_id
            or semantic_observation_hash(observation) != snapshot.content_hash
        ):
            raise WorldModelQueryIntegrityError(
                "world model evidence does not match the referenced snapshot"
            )
        return WorldModelScopedProjection(
            scope=snapshot.scope,
            snapshot_record_id=snapshot.record_id,
            snapshot_recorded_at=snapshot.recorded_at,
            active_projection=view.active_projection,
            provenance=WorldModelProvenance(
                source_reference=reference,
                scope_decision=snapshot.scope_decision,
                content_hash=snapshot.content_hash,
                evidence=observation.evidence,
                confidence=observation.confidence,
            ),
        )


def build_world_model_query_service() -> WorldModelQueryService:
    """Compose the query service from the server-admin adapters only.

    Fail-closed: when the service-role client is unavailable the
    adapters raise and no service is returned; there is no public/anon
    fallback and no HTTP route is registered by this composition.

    Optional env JARVIS_WORLD_MODEL_QUERY_POLICY_ID and
    JARVIS_WORLD_MODEL_QUERY_POLICY_VERSION (both or neither) bind the
    service to principals issued under that exact policy version.
    """
    import os

    from app.adapters.infrastructure.intelligence.supabase_intelligence_history import (
        SupabaseIntelligenceHistoryAdapter,
    )
    from app.adapters.infrastructure.intelligence.supabase_world_model_repository import (
        SupabaseWorldModelRepository,
    )

    policy_id = os.getenv("JARVIS_WORLD_MODEL_QUERY_POLICY_ID", "").strip() or None
    policy_version = (
        os.getenv("JARVIS_WORLD_MODEL_QUERY_POLICY_VERSION", "").strip() or None
    )
    return WorldModelQueryService(
        repository=SupabaseWorldModelRepository.from_server_admin_client(),
        history=SupabaseIntelligenceHistoryAdapter.from_server_admin_client(),
        expected_policy_id=policy_id,
        expected_policy_version=policy_version,
    )


__all__ = [
    "WorldModelProvenance",
    "WorldModelQueryIntegrityError",
    "WorldModelQueryNotAuthorized",
    "WorldModelQueryService",
    "WorldModelScopedPage",
    "WorldModelScopedProjection",
    "build_world_model_query_service",
]
