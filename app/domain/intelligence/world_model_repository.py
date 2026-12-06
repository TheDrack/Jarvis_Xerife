"""Append-only persistence contracts for the scope-isolated World Model."""

from __future__ import annotations

import hashlib
import json
from datetime import datetime, timezone
from enum import Enum
from collections.abc import Mapping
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
from pydantic_core import to_jsonable_python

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


def _canonical_value(value: object) -> object:
    if isinstance(value, BaseModel):
        value = value.model_dump(mode="python")
    if isinstance(value, datetime):
        if not _is_aware(value):
            raise ValueError("snapshot timestamps must be timezone-aware")
        return value.astimezone(timezone.utc).isoformat()
    if isinstance(value, Mapping):
        return {
            str(key): _canonical_value(item)
            for key, item in sorted(value.items(), key=lambda pair: str(pair[0]))
        }
    if isinstance(value, (tuple, list)):
        return [_canonical_value(item) for item in value]
    if isinstance(value, (set, frozenset)):
        items = [_canonical_value(item) for item in value]
        return sorted(items, key=lambda item: json.dumps(item, sort_keys=True))
    return to_jsonable_python(value, bytes_mode="base64")


def canonical_observation_hash(observation: IntelligenceObservation) -> str:
    """Hash the complete normalized source snapshot with timestamps canonicalized to UTC."""
    if not isinstance(observation, IntelligenceObservation):
        raise TypeError("observation must be an IntelligenceObservation")
    payload = _canonical_value(observation.model_dump(mode="python"))
    canonical = json.dumps(
        payload,
        sort_keys=True,
        separators=(",", ":"),
        ensure_ascii=False,
        allow_nan=False,
    )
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
        """Stable source-event key; unchanged by payload edits or projector upgrades."""
        intent = {
            "scope_class": self.scope.scope_class.value,
            "scope_id": self.scope.scope_id,
            "source_id": self.source_snapshot.source_id,
            "observation_id": self.source_snapshot.observation_id,
            "entity_type": self.source_snapshot.entity_type,
            "entity_id": self.source_snapshot.entity_id,
        }
        canonical = json.dumps(intent, sort_keys=True, separators=(",", ":"))
        return hashlib.sha256(canonical.encode("utf-8")).hexdigest()

    @property
    def projection_idempotency_key(self) -> str:
        return self.projection.idempotency_key


class WorldModelSnapshotRecord(BaseModel):
    """Immutable stored source snapshot and its deterministic projection."""

    model_config = ConfigDict(frozen=True, extra="forbid")

    record_id: RecordId
    write: WorldModelWrite
    recorded_at: datetime
    record_version: StrictInt = Field(ge=1)

    @field_validator("recorded_at")
    @classmethod
    def validate_recorded_at(cls, value: datetime) -> datetime:
        if not _is_aware(value):
            raise ValueError("recorded_at must be timezone-aware")
        return value


class WorldModelAppendStatus(str, Enum):
    INSERTED = "inserted"
    DUPLICATE = "duplicate"
    IDEMPOTENCY_CONFLICT = "idempotency_conflict"
    IN_PROGRESS = "in_progress"


class WorldModelAppendResult(BaseModel):
    """Atomic append outcome; conflicting retries never overwrite prior evidence."""

    model_config = ConfigDict(frozen=True, extra="forbid")

    status: WorldModelAppendStatus
    scope: ScopeReference
    idempotency_key: IdempotencyKey
    record: WorldModelSnapshotRecord | None = None
    retry_after_seconds: StrictInt | None = Field(default=None, ge=1)

    @model_validator(mode="after")
    def validate_result(self) -> "WorldModelAppendResult":
        if self.status in {
            WorldModelAppendStatus.IDEMPOTENCY_CONFLICT,
            WorldModelAppendStatus.IN_PROGRESS,
        }:
            if self.record is not None:
                raise ValueError("conflict or in-progress results cannot return a record")
            if (
                self.status is WorldModelAppendStatus.IN_PROGRESS
                and self.retry_after_seconds is None
            ):
                raise ValueError("in-progress result requires retry_after_seconds")
            if (
                self.status is WorldModelAppendStatus.IDEMPOTENCY_CONFLICT
                and self.retry_after_seconds is not None
            ):
                raise ValueError("idempotency conflict is not a retryable lock timeout")
            return self
        if self.retry_after_seconds is not None:
            raise ValueError("completed append results cannot request a retry delay")
        if self.record is None:
            raise ValueError("inserted or duplicate append results require the stored record")
        if self.record.write.scope != self.scope:
            raise ValueError("append result record belongs to a different scope")
        if self.record.write.idempotency_key != self.idempotency_key:
            raise ValueError("append result record has a different idempotency key")
        return self


class WorldModelSnapshotCursor(BaseModel):
    """Stable keyset cursor ordered by (observed_at, record_id)."""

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
    """One deterministic, single-scope page for replay or reconstruction."""

    model_config = ConfigDict(frozen=True, extra="forbid")

    scope: ScopeReference
    entity_id: EntityId
    records: tuple[WorldModelSnapshotRecord, ...]
    next_cursor: WorldModelSnapshotCursor | None
    has_more: StrictBool

    @model_validator(mode="after")
    def validate_page(self) -> "WorldModelSnapshotPage":
        for record in self.records:
            if record.write.scope != self.scope:
                raise ValueError("snapshot page cannot contain records from another scope")
            if record.write.projection.entity_id != self.entity_id:
                raise ValueError("snapshot page cannot contain another entity")
        keys = [
            (record.write.projection.observed_at, record.record_id)
            for record in self.records
        ]
        if keys != sorted(keys):
            raise ValueError("snapshot records must be ordered by observed_at and record_id")
        if self.has_more:
            if not self.records or self.next_cursor is None:
                raise ValueError("snapshot page with more records requires a cursor")
            last = self.records[-1]
            expected = WorldModelSnapshotCursor(
                observed_at=last.write.projection.observed_at,
                record_id=last.record_id,
            )
            if self.next_cursor != expected:
                raise ValueError("snapshot page cursor must identify its final record")
        elif self.next_cursor is not None:
            raise ValueError("snapshot page without more records cannot expose a cursor")
        return self


class WorldModelPromotionCommand(BaseModel):
    """Compare-and-swap promotion of an active projection version, never a snapshot."""

    model_config = ConfigDict(frozen=True, extra="forbid")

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
    """Compare-and-swap outcome for the active projection pointer."""

    model_config = ConfigDict(frozen=True, extra="forbid")

    status: WorldModelPromotionStatus
    current_projector_version: ProjectorVersion | None = None
    active_projection: WorldModelProjection | None = None

    @model_validator(mode="after")
    def validate_result(self) -> "WorldModelPromotionResult":
        if self.status is WorldModelPromotionStatus.PROMOTED:
            if self.active_projection is None:
                raise ValueError("promoted result requires an active projection")
            if self.current_projector_version != self.active_projection.projector_version:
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
    "WorldModelAppendResult",
    "WorldModelAppendStatus",
    "WorldModelPromotionCommand",
    "WorldModelPromotionResult",
    "WorldModelPromotionStatus",
    "WorldModelSnapshotCursor",
    "WorldModelSnapshotPage",
    "WorldModelSnapshotRecord",
    "WorldModelWrite",
    "canonical_observation_hash",
]
