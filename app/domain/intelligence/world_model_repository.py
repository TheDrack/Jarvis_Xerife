"""Immutable source snapshots and independently versioned World Model projections."""

from __future__ import annotations

import hashlib
import json
from datetime import datetime, timezone
from enum import Enum
from typing import Annotated

from pydantic import (
    BaseModel,
    ConfigDict,
    Field,
    StrictBool,
    StrictInt,
    StringConstraints,
    field_validator,
    model_validator,
)

from app.domain.intelligence.contracts import IntelligenceObservation
from app.domain.intelligence.source_scope_policy import (
    ScopeDecisionStatus,
    ScopeReference,
    SourceScopeDecision,
)
from app.domain.intelligence.world_model import WorldModelProjection


RecordId = Annotated[str, StringConstraints(strip_whitespace=True, min_length=1, max_length=200)]
EntityId = Annotated[str, StringConstraints(pattern=r"^entity:[0-9a-f]{64}$")]
IdempotencyKey = Annotated[str, StringConstraints(pattern=r"^[0-9a-f]{64}$")]
ProjectorVersion = Annotated[str, StringConstraints(strip_whitespace=True, min_length=1, max_length=80)]


def _is_aware(value: object) -> bool:
    return (
        isinstance(value, datetime)
        and value.tzinfo is not None
        and value.utcoffset() is not None
    )


def canonical_observation_hash(observation: IntelligenceObservation) -> str:
    """Hash semantic content, excluding volatile observation and collection times."""
    if not isinstance(observation, IntelligenceObservation):
        raise TypeError("observation must be an IntelligenceObservation")
    semantic = observation.model_dump(mode="json")
    semantic.pop("observed_at", None)
    evidence = semantic.get("evidence")
    if isinstance(evidence, dict):
        semantic["evidence"] = {
            key: value for key, value in evidence.items() if key != "collected_at"
        }
    elif isinstance(evidence, list):
        semantic["evidence"] = [
            {key: value for key, value in item.items() if key != "collected_at"}
            if isinstance(item, dict) else item
            for item in evidence
        ]
    encoded = json.dumps(
        semantic,
        ensure_ascii=False,
        sort_keys=True,
        separators=(",", ":"),
        allow_nan=False,
    ).encode("utf-8")
    return hashlib.sha256(encoded).hexdigest()


def source_event_idempotency_key(
    scope: ScopeReference,
    observation: IntelligenceObservation,
) -> str:
    """Stable key for one source event, independent of content and projector version."""
    if not _is_aware(observation.observed_at):
        raise ValueError("source observation observed_at must be timezone-aware")
    intent = {
        "scope_class": scope.scope_class.value,
        "scope_id": scope.scope_id,
        "source_id": observation.source_id,
        "observation_id": observation.observation_id,
        "entity_type": observation.entity_type,
        "entity_id": observation.entity_id,
        "observed_at": observation.observed_at.astimezone(timezone.utc).isoformat(),
    }
    canonical = json.dumps(intent, sort_keys=True, separators=(",", ":"))
    return hashlib.sha256(canonical.encode("utf-8")).hexdigest()


class WorldModelWrite(BaseModel):
    """Atomic source-snapshot plus projection command bound to a policy decision."""

    model_config = ConfigDict(frozen=True, extra="forbid")

    source_snapshot: IntelligenceObservation
    projection: WorldModelProjection
    scope_decision: SourceScopeDecision

    @model_validator(mode="after")
    def validate_write_binding(self) -> "WorldModelWrite":
        decision = self.scope_decision
        projection = self.projection
        snapshot = self.source_snapshot
        if (
            decision.status is not ScopeDecisionStatus.AUTHORIZED
            or not decision.projection_allowed
            or decision.scope is None
        ):
            raise ValueError("World Model writes require an authorized projection decision")
        if projection.scope_id != decision.scope.scope_id:
            raise ValueError("projection scope does not match the authorized scope")
        if (
            projection.source_id != decision.source_id
            or snapshot.source_id != decision.source_id
        ):
            raise ValueError("source IDs do not match the authorized source")
        if (
            projection.entity_type != snapshot.entity_type
            or projection.provider_entity_id != snapshot.entity_id
        ):
            raise ValueError("projection entity does not match the source snapshot")
        if not _is_aware(snapshot.observed_at) or (
            projection.observed_at != snapshot.observed_at.astimezone(timezone.utc)
        ):
            raise ValueError("projection observed_at does not match the UTC source instant")
        if projection.snapshot_content_hash != canonical_observation_hash(snapshot):
            raise ValueError("projection content hash does not match the source snapshot")
        if (
            projection.identity_kind == "shared"
            and projection.identity_namespace not in decision.shared_identity_namespaces
        ):
            raise ValueError("shared identity namespace is not allowlisted by source policy")
        return self

    @property
    def scope(self) -> ScopeReference:
        assert self.scope_decision.scope is not None
        return self.scope_decision.scope

    @property
    def source_snapshot_hash(self) -> str:
        return canonical_observation_hash(self.source_snapshot)

    @property
    def idempotency_key(self) -> str:
        return source_event_idempotency_key(self.scope, self.source_snapshot)

    @property
    def projection_idempotency_key(self) -> str:
        return self.projection.idempotency_key


class WorldModelSnapshotRecord(BaseModel):
    """Immutable source evidence; projection versions are stored separately."""

    model_config = ConfigDict(frozen=True, extra="forbid")

    record_id: RecordId
    scope: ScopeReference
    source_snapshot: IntelligenceObservation
    scope_decision: SourceScopeDecision
    idempotency_key: IdempotencyKey
    content_hash: IdempotencyKey
    recorded_at: datetime
    record_version: StrictInt = Field(ge=1)

    @field_validator("recorded_at")
    @classmethod
    def validate_recorded_at(cls, value: datetime) -> datetime:
        if not _is_aware(value):
            raise ValueError("recorded_at must be timezone-aware")
        return value

    @model_validator(mode="after")
    def validate_snapshot_record(self) -> "WorldModelSnapshotRecord":
        decision = self.scope_decision
        if (
            decision.status is not ScopeDecisionStatus.AUTHORIZED
            or not decision.projection_allowed
            or decision.scope != self.scope
            or decision.source_id != self.source_snapshot.source_id
        ):
            raise ValueError("snapshot record must preserve its authorized source scope")
        if self.content_hash != canonical_observation_hash(self.source_snapshot):
            raise ValueError("snapshot record content hash does not match source evidence")
        if self.idempotency_key != source_event_idempotency_key(
            self.scope, self.source_snapshot
        ):
            raise ValueError("snapshot record idempotency key does not match source event")
        return self

    @classmethod
    def from_write(
        cls,
        write: WorldModelWrite,
        *,
        record_id: str,
        recorded_at: datetime,
        record_version: int = 1,
    ) -> "WorldModelSnapshotRecord":
        return cls(
            record_id=record_id,
            scope=write.scope,
            source_snapshot=write.source_snapshot,
            scope_decision=write.scope_decision,
            idempotency_key=write.idempotency_key,
            content_hash=write.source_snapshot_hash,
            recorded_at=recorded_at,
            record_version=record_version,
        )


class WorldModelProjectionRecord(BaseModel):
    """One immutable projector-version result attached to a source snapshot."""

    model_config = ConfigDict(frozen=True, extra="forbid")

    record_id: RecordId
    snapshot_record_id: RecordId
    scope_decision: SourceScopeDecision
    projection: WorldModelProjection
    recorded_at: datetime
    record_version: StrictInt = Field(ge=1)

    @field_validator("recorded_at")
    @classmethod
    def validate_recorded_at(cls, value: datetime) -> datetime:
        if not _is_aware(value):
            raise ValueError("recorded_at must be timezone-aware")
        return value

    @property
    def scope(self) -> ScopeReference:
        assert self.scope_decision.scope is not None
        return self.scope_decision.scope

    @model_validator(mode="after")
    def validate_projection_scope(self) -> "WorldModelProjectionRecord":
        decision = self.scope_decision
        if (
            decision.status is not ScopeDecisionStatus.AUTHORIZED
            or not decision.projection_allowed
            or decision.scope is None
            or self.projection.scope_id != decision.scope.scope_id
            or self.projection.source_id != decision.source_id
        ):
            raise ValueError("projection record must preserve its authorized source scope")
        if (
            self.projection.identity_kind == "shared"
            and self.projection.identity_namespace not in decision.shared_identity_namespaces
        ):
            raise ValueError("projection shared identity is not allowlisted by its policy")
        return self


class WorldModelSnapshotView(BaseModel):
    """Read model joining immutable source evidence to its active projection."""

    model_config = ConfigDict(frozen=True, extra="forbid")

    snapshot: WorldModelSnapshotRecord
    active_projection: WorldModelProjectionRecord

    @model_validator(mode="after")
    def validate_snapshot_projection_pair(self) -> "WorldModelSnapshotView":
        snapshot = self.snapshot
        projection_record = self.active_projection
        projection = projection_record.projection
        source = snapshot.source_snapshot
        projection_decision = projection_record.scope_decision
        if (
            projection_record.snapshot_record_id != snapshot.record_id
            or projection_record.scope != snapshot.scope
        ):
            raise ValueError("active projection must reference this snapshot in the same scope")
        if (
            projection.source_id != source.source_id
            or projection_decision.source_id != source.source_id
            or projection.entity_type != source.entity_type
            or projection.provider_entity_id != source.entity_id
            or projection.observed_at != source.observed_at.astimezone(timezone.utc)
            or projection.snapshot_content_hash != snapshot.content_hash
        ):
            raise ValueError("active projection does not describe the stored source snapshot")
        return self


class WorldModelPersistStatus(str, Enum):
    INSERTED = "inserted"
    DUPLICATE = "duplicate"
    REPROJECTED = "reprojected"
    IDEMPOTENCY_CONFLICT = "idempotency_conflict"
    IN_PROGRESS = "in_progress"


class WorldModelPersistResult(BaseModel):
    """Atomic persistence outcome for source evidence and one projection version."""

    model_config = ConfigDict(frozen=True, extra="forbid")

    status: WorldModelPersistStatus
    snapshot_record: WorldModelSnapshotRecord | None = None
    projection_record: WorldModelProjectionRecord | None = None
    snapshot_inserted: StrictBool = False
    projection_inserted: StrictBool = False
    retry_after_seconds: StrictInt | None = Field(default=None, ge=1)

    @model_validator(mode="after")
    def validate_result(self) -> "WorldModelPersistResult":
        if self.status in {
            WorldModelPersistStatus.IDEMPOTENCY_CONFLICT,
            WorldModelPersistStatus.IN_PROGRESS,
        }:
            if (
                self.snapshot_record is not None
                or self.projection_record is not None
                or self.snapshot_inserted
                or self.projection_inserted
            ):
                raise ValueError("conflict or in-progress result cannot expose persisted records")
            if (
                self.status is WorldModelPersistStatus.IN_PROGRESS
                and self.retry_after_seconds is None
            ):
                raise ValueError("in-progress result requires retry_after_seconds")
            if (
                self.status is WorldModelPersistStatus.IDEMPOTENCY_CONFLICT
                and self.retry_after_seconds is not None
            ):
                raise ValueError("idempotency conflict is not a retryable lock timeout")
            return self
        if self.retry_after_seconds is not None:
            raise ValueError("completed persistence result cannot request a retry delay")
        if self.snapshot_record is None or self.projection_record is None:
            raise ValueError("successful persistence result requires snapshot and projection records")
        if (
            self.projection_record.snapshot_record_id != self.snapshot_record.record_id
            or self.projection_record.scope != self.snapshot_record.scope
        ):
            raise ValueError("persisted projection must reference the returned source snapshot")
        WorldModelSnapshotView(
            snapshot=self.snapshot_record,
            active_projection=self.projection_record,
        )
        if self.status is WorldModelPersistStatus.INSERTED and not self.snapshot_inserted:
            raise ValueError("inserted result must insert the source snapshot")
        if self.status is WorldModelPersistStatus.DUPLICATE and (
            self.snapshot_inserted or self.projection_inserted
        ):
            raise ValueError("duplicate result cannot insert new records")
        if self.status is WorldModelPersistStatus.REPROJECTED and (
            self.snapshot_inserted or not self.projection_inserted
        ):
            raise ValueError("reprojected result requires an existing snapshot and new projection")
        return self


class WorldModelSnapshotCursor(BaseModel):
    """Stable keyset cursor ordered by (observed_at, source record ID)."""

    model_config = ConfigDict(frozen=True, extra="forbid")

    observed_at: datetime
    record_id: RecordId

    @field_validator("observed_at")
    @classmethod
    def validate_observed_at(cls, value: datetime) -> datetime:
        if not _is_aware(value):
            raise ValueError("cursor observed_at must be timezone-aware")
        return value.astimezone(timezone.utc)


class WorldModelSnapshotPage(BaseModel):
    """One deterministic page of active projections for a single canonical entity."""

    model_config = ConfigDict(frozen=True, extra="forbid")

    scope: ScopeReference
    entity_id: EntityId
    records: tuple[WorldModelSnapshotView, ...]
    next_cursor: WorldModelSnapshotCursor | None
    has_more: StrictBool

    @model_validator(mode="after")
    def validate_page(self) -> "WorldModelSnapshotPage":
        for view in self.records:
            if view.snapshot.scope != self.scope:
                raise ValueError("snapshot page cannot contain records from another scope")
            if view.active_projection.projection.entity_id != self.entity_id:
                raise ValueError("snapshot page cannot contain another canonical entity")
        keys = [
            (
                view.active_projection.projection.observed_at,
                view.snapshot.record_id,
            )
            for view in self.records
        ]
        if keys != sorted(keys):
            raise ValueError("snapshot records must be ordered by observed_at and record_id")
        if self.has_more:
            if not self.records or self.next_cursor is None:
                raise ValueError("snapshot page with more records requires a cursor")
            last = self.records[-1]
            expected = WorldModelSnapshotCursor(
                observed_at=last.active_projection.projection.observed_at,
                record_id=last.snapshot.record_id,
            )
            if self.next_cursor != expected:
                raise ValueError("snapshot page cursor must identify its final record")
        elif self.next_cursor is not None:
            raise ValueError("snapshot page without more records cannot expose a cursor")
        return self


class WorldModelPromotionCommand(BaseModel):
    """Compare-and-swap promotion for one source snapshot's active projection."""

    model_config = ConfigDict(frozen=True, extra="forbid")

    snapshot_record_id: RecordId
    scope_decision: SourceScopeDecision
    expected_projector_version: ProjectorVersion | None
    replacement: WorldModelProjection

    @model_validator(mode="after")
    def validate_promotion(self) -> "WorldModelPromotionCommand":
        decision = self.scope_decision
        projection = self.replacement
        if (
            decision.status is not ScopeDecisionStatus.AUTHORIZED
            or not decision.projection_allowed
            or decision.scope is None
        ):
            raise ValueError("projection promotion requires an authorized scope decision")
        if projection.scope_id != decision.scope.scope_id:
            raise ValueError("replacement projection belongs to another scope")
        if projection.source_id != decision.source_id:
            raise ValueError("replacement projection belongs to another source")
        if (
            projection.identity_kind == "shared"
            and projection.identity_namespace not in decision.shared_identity_namespaces
        ):
            raise ValueError("replacement shared identity namespace is not allowlisted")
        if self.expected_projector_version == projection.projector_version:
            raise ValueError("replacement projector version must differ from expected version")
        return self


class WorldModelPromotionStatus(str, Enum):
    PROMOTED = "promoted"
    VERSION_CONFLICT = "version_conflict"
    NOT_FOUND = "not_found"
    REJECTED = "rejected"


class WorldModelPromotionResult(BaseModel):
    """Compare-and-swap outcome for one snapshot's active projection pointer."""

    model_config = ConfigDict(frozen=True, extra="forbid")

    status: WorldModelPromotionStatus
    current_projector_version: ProjectorVersion | None = None
    active_projection: WorldModelProjectionRecord | None = None

    @model_validator(mode="after")
    def validate_result(self) -> "WorldModelPromotionResult":
        if self.status is WorldModelPromotionStatus.PROMOTED:
            if self.active_projection is None:
                raise ValueError("promoted result requires an active projection")
            if self.current_projector_version != self.active_projection.projection.projector_version:
                raise ValueError("promoted result version must match the active projection")
        if self.status is WorldModelPromotionStatus.VERSION_CONFLICT:
            if self.current_projector_version is None:
                raise ValueError("version conflict must report the current projector version")
        if self.status is WorldModelPromotionStatus.NOT_FOUND and (
            self.current_projector_version is not None or self.active_projection is not None
        ):
            raise ValueError("not-found result cannot report an active projection")
        return self


__all__ = [
    "WorldModelPersistResult",
    "WorldModelPersistStatus",
    "WorldModelPromotionCommand",
    "WorldModelPromotionResult",
    "WorldModelPromotionStatus",
    "WorldModelProjectionRecord",
    "WorldModelSnapshotCursor",
    "WorldModelSnapshotPage",
    "WorldModelSnapshotRecord",
    "WorldModelSnapshotView",
    "WorldModelWrite",
    "canonical_observation_hash",
    "source_event_idempotency_key",
]
