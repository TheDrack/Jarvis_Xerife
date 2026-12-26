"""Provider-neutral, provenance-preserving intelligence event contracts."""

from __future__ import annotations

import hashlib
import json
from datetime import datetime, timezone
from math import isfinite
from typing import Any, Optional

from pydantic import (
    BaseModel,
    ConfigDict,
    Field,
    HttpUrl,
    field_validator,
    model_validator,
)


class GeoPoint(BaseModel):
    model_config = ConfigDict(frozen=True, extra="forbid")
    latitude: float = Field(ge=-90, le=90)
    longitude: float = Field(ge=-180, le=180)


class IntelligenceEvidence(BaseModel):
    """Traceable source reference; external content remains untrusted data."""

    model_config = ConfigDict(frozen=True, extra="forbid")
    source_id: str = Field(min_length=1, max_length=100)
    source_name: str = Field(min_length=1, max_length=160)
    url: HttpUrl
    publisher: Optional[str] = Field(default=None, max_length=200)
    published_at: Optional[datetime] = None
    collected_at: datetime = Field(default_factory=lambda: datetime.now(timezone.utc))
    license_or_terms: str = Field(min_length=1, max_length=500)


class IntelligenceEvent(BaseModel):
    """Normalized event shared by feeds, agents, history and future map views."""

    model_config = ConfigDict(frozen=True, extra="forbid")
    event_id: str = Field(min_length=1, max_length=160)
    source_id: str = Field(min_length=1, max_length=100)
    domain: str = Field(min_length=1, max_length=80)
    category: str = Field(min_length=1, max_length=100)
    title: str = Field(min_length=1, max_length=500)
    summary: Optional[str] = Field(default=None, max_length=4000)
    url: HttpUrl
    published_at: Optional[datetime] = None
    occurred_at: Optional[datetime] = None
    observed_at: datetime = Field(default_factory=lambda: datetime.now(timezone.utc))
    location: Optional[GeoPoint] = None
    track: Optional[Any] = None
    cone: Optional[Any] = None
    magnitude: Optional[float] = None
    magnitude_unit: Optional[str] = Field(default=None, max_length=40)
    evidence: IntelligenceEvidence


class SourceHealth(BaseModel):
    model_config = ConfigDict(frozen=True, extra="forbid")
    source_id: str
    available: bool
    observed_at: datetime = Field(default_factory=lambda: datetime.now(timezone.utc))
    error_code: Optional[str] = None


class ConfidenceDimension(BaseModel):
    """One ADR-007 confidence dimension; unknown stays null, never 1.0.

    A known value is finite and bounded to [0, 1] and must carry the
    method and version that produced it. An unknown dimension is fully
    null (value, method and version), so a half-declared score cannot
    enter the contract.
    """

    model_config = ConfigDict(frozen=True, extra="forbid")
    value: Optional[float] = None
    method: Optional[str] = Field(default=None, min_length=1, max_length=120)
    version: Optional[str] = Field(default=None, min_length=1, max_length=40)

    @field_validator("value", mode="before")
    @classmethod
    def validate_value_type(cls, value: Any) -> Any:
        if value is not None and (
            isinstance(value, bool) or not isinstance(value, (int, float))
        ):
            raise ValueError("confidence value must be a number or null")
        return value

    @model_validator(mode="after")
    def validate_known_or_unknown(self) -> "ConfidenceDimension":
        if self.value is None:
            if self.method is not None or self.version is not None:
                raise ValueError(
                    "unknown confidence must keep method and version null"
                )
            return self
        if not isfinite(self.value) or not 0.0 <= self.value <= 1.0:
            raise ValueError("confidence value must be finite and within [0, 1]")
        if not (self.method and self.method.strip()):
            raise ValueError("known confidence requires a method")
        if not (self.version and self.version.strip()):
            raise ValueError("known confidence requires a version")
        return self


class ObservationConfidenceProfile(BaseModel):
    """Versioned ADR-007 section 2.3 confidence profile (four dimensions).

    The dimensions are independent concepts and are never collapsed into
    one number, nor substituted by the prospecting ConfidenceAssessment
    (0-100 scale) or by OSINT graph heuristics. Absent profile means the
    observation declares no confidence at all.
    """

    model_config = ConfigDict(frozen=True, extra="forbid")
    schema_version: int = Field(default=1, ge=1, le=1)
    source_reliability: Optional[ConfidenceDimension] = None
    observation_confidence: Optional[ConfidenceDimension] = None
    identity_match_confidence: Optional[ConfidenceDimension] = None
    assertion_confidence: Optional[ConfidenceDimension] = None


class IntelligenceObservation(BaseModel):
    """One provider observation of a moving entity or mapped asset."""

    model_config = ConfigDict(frozen=True, extra="forbid")
    observation_id: str = Field(min_length=1, max_length=160)
    source_id: str = Field(min_length=1, max_length=100)
    entity_type: str = Field(min_length=1, max_length=80)
    entity_id: str = Field(min_length=1, max_length=160)
    observed_at: datetime
    position: Optional[GeoPoint] = None
    attributes: dict[str, str | int | float | bool | None] = Field(
        default_factory=dict, max_length=64
    )
    evidence: tuple[IntelligenceEvidence, ...] = Field(min_length=1, max_length=8)
    confidence: Optional[ObservationConfidenceProfile] = None

    @field_validator("attributes")
    @classmethod
    def validate_attributes(
        cls, value: dict[str, str | int | float | bool | None]
    ) -> dict[str, str | int | float | bool | None]:
        for key, item in value.items():
            if not key or len(key) > 80:
                raise ValueError("observation attribute keys must contain 1-80 characters")
            if isinstance(item, str) and len(item) > 1000:
                raise ValueError("observation string attributes must be <= 1000 characters")
            if isinstance(item, float) and not isfinite(item):
                raise ValueError("observation numeric attributes must be finite")
        return value


def semantic_observation_hash(observation: IntelligenceObservation) -> str:
    """Canonical semantic hash of one observation (ADR-004).

    Preserves observed_at (observations from different times remain distinct)
    and excludes only the volatile evidence collected_at. This is the single
    definition of the observation content_hash: the ADR-004 history adapter,
    the Desktop history adapter and the World Model must all use it, so a
    projection references exactly the stored snapshot row.
    """
    if not isinstance(observation, IntelligenceObservation):
        raise TypeError("observation must be an IntelligenceObservation")
    semantic = observation.model_dump(mode="json")
    if semantic.get("confidence") is None:
        # Legacy compatibility: snapshots stored before the ADR-007
        # confidence profile existed hashed without this key. Omitting a
        # null profile preserves their content_hash; an explicitly
        # declared profile is part of the semantic content and changes it.
        semantic.pop("confidence", None)
    evidence = semantic.get("evidence")
    if isinstance(evidence, list):
        semantic["evidence"] = [
            {key: value for key, value in item.items() if key != "collected_at"}
            if isinstance(item, dict)
            else item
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


class SourceObservationReference(BaseModel):
    """Natural-key reference to one ADR-004 observation snapshot row.

    Identifies exactly one row of intelligence_observation_snapshots by its
    unique key (source_id, entity_type, entity_id, observed_at, content_hash).
    Carries no payload: the row itself is the evidence. A World Model record
    holds this reference instead of duplicating the observation (ADR-007).
    """

    model_config = ConfigDict(frozen=True, extra="forbid")

    source_id: str = Field(min_length=1, max_length=100)
    entity_type: str = Field(min_length=1, max_length=80)
    entity_id: str = Field(min_length=1, max_length=160)
    observed_at: datetime
    content_hash: str = Field(pattern=r"^[0-9a-f]{64}$")

    @field_validator("observed_at")
    @classmethod
    def validate_observed_at(cls, value: datetime) -> datetime:
        if value.tzinfo is None or value.utcoffset() is None:
            raise ValueError("reference observed_at must be timezone-aware")
        return value.astimezone(timezone.utc)

    @classmethod
    def from_observation(
        cls, observation: IntelligenceObservation
    ) -> "SourceObservationReference":
        """Build the reference for an observation, hashing its semantic content."""
        return cls(
            source_id=observation.source_id,
            entity_type=observation.entity_type,
            entity_id=observation.entity_id,
            observed_at=observation.observed_at,
            content_hash=semantic_observation_hash(observation),
        )


class IntelligenceBatch(BaseModel):
    model_config = ConfigDict(frozen=True, extra="forbid")
    events: tuple[IntelligenceEvent, ...] = ()
    observations: tuple[IntelligenceObservation, ...] = ()
    sources: tuple[SourceHealth, ...] = ()


class IntelligenceCorrelation(BaseModel):
    """Conservative relationship candidate; never proof of corroboration."""

    model_config = ConfigDict(frozen=True, extra="forbid")
    correlation_id: str = Field(min_length=1, max_length=160)
    event_ids: tuple[str, ...] = Field(min_length=2)
    basis: str = Field(pattern="^(same_url|same_headline)$")
    status: str = Field(default="candidate", pattern="^candidate$")
    distinct_source_count: int = Field(ge=1)


class IntelligenceReport(BaseModel):
    """Deterministic synthesis result with source health and provenance intact."""

    model_config = ConfigDict(frozen=True, extra="forbid")
    events: tuple[IntelligenceEvent, ...] = ()
    sources: tuple[SourceHealth, ...] = ()
    correlations: tuple[IntelligenceCorrelation, ...] = ()
    observations: tuple[IntelligenceObservation, ...] = ()
    input_event_count: int = Field(ge=0)
    unique_event_count: int = Field(ge=0)
    duplicate_event_count: int = Field(ge=0)
    input_observation_count: int = Field(default=0, ge=0)
    unique_observation_count: int = Field(default=0, ge=0)
    duplicate_observation_count: int = Field(default=0, ge=0)
    generated_at: datetime = Field(default_factory=lambda: datetime.now(timezone.utc))
