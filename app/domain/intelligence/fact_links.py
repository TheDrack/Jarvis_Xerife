"""Fact-link contracts and pure projector (WM-FACT-LINKS-01, slice 1).

Design approved 2026-12-26 (A2 + B1 + C1), with the owner's correction:
sources are NOT a fixed list. The desktop already brings news from many
areas continuously; what was missing is the intelligence that links
countless news items. So any source may appear dynamically, starts with
a conservative class-default reliability (B1), and earns trust by its
own history (reputation learning is slice 5). Quarantine here is a
confidence state, not a door: everything enters as evidence, but a
quarantined source cannot sustain a ``supported`` link, cannot
corroborate anyone and cannot become current state.

This module is pure domain: typed immutable contracts plus a
deterministic projector (assertions -> current state + change events).
No DDL, no persistence, no LLM (A2 keeps the LLM as proposer in slice 6;
the deterministic judge is slice 4). Causality is deliberately absent
from the relation vocabulary: ``affects_candidate`` is the strongest
claim this criterion allows.
"""

from __future__ import annotations

import uuid
from datetime import datetime
from enum import Enum
from math import isfinite
from typing import Any, Optional

from pydantic import BaseModel, ConfigDict, Field, field_validator, model_validator

from app.domain.intelligence.contracts import (
    ConfidenceDimension,
    ObservationConfidenceProfile,
)

# ---------------------------------------------------------------------------
# Source class policy (B1): open sources, conservative class defaults.
# ---------------------------------------------------------------------------

SOURCE_CLASS_POLICY_METHOD = "source-class-default"
SOURCE_CLASS_POLICY_VERSION = "1"


class SourceClass(str, Enum):
    OFFICIAL = "official"
    ESTABLISHED_MEDIA = "established_media"
    AGGREGATOR = "aggregator"
    SOCIAL = "social"
    UNKNOWN = "unknown"


# Declared policy values, not measurements. A source never gains trust by
# being on a list; it starts at its class default and reputation learning
# (slice 5) moves it within the class ceiling.
SOURCE_CLASS_DEFAULT_RELIABILITY: dict[SourceClass, float] = {
    SourceClass.OFFICIAL: 0.90,
    SourceClass.ESTABLISHED_MEDIA: 0.60,
    SourceClass.AGGREGATOR: 0.50,
    SourceClass.SOCIAL: 0.30,
    SourceClass.UNKNOWN: 0.20,
}

# Ceiling a source of each class may reach through reputation learning.
SOURCE_CLASS_RELIABILITY_CEILING: dict[SourceClass, float] = {
    SourceClass.OFFICIAL: 0.98,
    SourceClass.ESTABLISHED_MEDIA: 0.85,
    SourceClass.AGGREGATOR: 0.75,
    SourceClass.SOCIAL: 0.60,
    SourceClass.UNKNOWN: 0.50,
}


def source_class_reliability(source_class: SourceClass) -> ConfidenceDimension:
    """B1 class-default source_reliability dimension, method declared."""
    return ConfidenceDimension(
        value=SOURCE_CLASS_DEFAULT_RELIABILITY[source_class],
        method=SOURCE_CLASS_POLICY_METHOD,
        version=SOURCE_CLASS_POLICY_VERSION,
    )


class SourceRecord(BaseModel):
    """Dynamically registered source; no human approves individual sources.

    ``quarantined`` is a confidence state: the source's assertions enter
    as evidence but sustain nothing until clean history releases it
    (release rule is slice 5). A brand-new or unknown source starts
    quarantined by construction.
    """

    model_config = ConfigDict(frozen=True, extra="forbid")
    source_id: str = Field(min_length=1, max_length=200)
    domain: str = Field(min_length=1, max_length=253)
    display_name: Optional[str] = Field(default=None, max_length=200)
    source_class: SourceClass = SourceClass.UNKNOWN
    first_seen_at: datetime
    last_seen_at: datetime
    items_seen: int = Field(default=0, ge=0)
    corroborations: int = Field(default=0, ge=0)
    contradictions: int = Field(default=0, ge=0)
    quarantined: bool = True

    @model_validator(mode="after")
    def validate_quarantine_start(self) -> "SourceRecord":
        if self.last_seen_at < self.first_seen_at:
            raise ValueError("last_seen_at must not precede first_seen_at")
        if self.source_class is SourceClass.UNKNOWN and not self.quarantined:
            raise ValueError("unknown-class source must start quarantined (B1)")
        return self

    @property
    def reliability(self) -> ConfidenceDimension:
        return source_class_reliability(self.source_class)

    @property
    def can_sustain(self) -> bool:
        """Whether assertions from this source may sustain links/state."""
        return not self.quarantined


def source_id_for_domain(domain: str) -> str:
    """Deterministic source_id derived from the publisher domain."""
    normalized = domain.strip().lower().removeprefix("www.")
    if not normalized or " " in normalized or "/" in normalized:
        raise ValueError(f"invalid source domain: {domain!r}")
    return f"src:{normalized}"


# ---------------------------------------------------------------------------
# Assertion: what a source claimed, with owner, time and confidence.
# ---------------------------------------------------------------------------

PREDICATE_VOCABULARY_VERSION = "1"

# Closed, versioned predicate vocabulary. Extending it is a new version,
# never a free-form string from a feed or an LLM.
ASSERTION_PREDICATES = frozenset(
    {
        "price",
        "index_level",
        "percent_change",
        "event_occurred",
        "alert_level",
        "magnitude",
        "status",
        "headline_topic",
    }
)


class AssertionValue(BaseModel):
    """Typed assertion value: number+unit, enum/text, or boolean."""

    model_config = ConfigDict(frozen=True, extra="forbid")
    number: Optional[float] = None
    unit: Optional[str] = Field(default=None, max_length=40)
    text: Optional[str] = Field(default=None, min_length=1, max_length=500)
    boolean: Optional[bool] = None

    @field_validator("number", mode="before")
    @classmethod
    def validate_number_type(cls, value: Any) -> Any:
        if value is not None and (
            isinstance(value, bool) or not isinstance(value, (int, float))
        ):
            raise ValueError("assertion number must be a number or null")
        return value

    @model_validator(mode="after")
    def validate_exactly_one(self) -> "AssertionValue":
        present = [
            self.number is not None,
            self.text is not None,
            self.boolean is not None,
        ]
        if sum(present) != 1:
            raise ValueError("assertion value must carry exactly one typed value")
        if self.number is not None and not isfinite(self.number):
            raise ValueError("assertion number must be finite")
        if self.unit is not None and self.number is None:
            raise ValueError("unit requires a numeric value")
        return self


_FACT_LINK_NAMESPACE = uuid.UUID("7a3f9c1e-5b2d-4e8a-9c6f-1d4b8a2e5f70")


def deterministic_id(kind: str, idempotency_key: str) -> str:
    """UUIDv5 from the scoped idempotency key (PR #962 pattern)."""
    if not kind or not idempotency_key:
        raise ValueError("kind and idempotency_key are required")
    return str(uuid.uuid5(_FACT_LINK_NAMESPACE, f"{kind}:{idempotency_key}"))


class Assertion(BaseModel):
    """Immutable typed claim by one source about one entity (ADR-007 §2.1).

    An assertion is an allegation with an owner, not truth. Scope is
    mandatory and never crossed. ``evidence_ref`` points at the stored
    observation/news item that carries the claim.
    """

    model_config = ConfigDict(frozen=True, extra="forbid")
    scope_id: str = Field(min_length=1, max_length=200)
    entity_id: str = Field(min_length=1, max_length=200)
    predicate: str = Field(min_length=1, max_length=80)
    predicate_vocabulary_version: str = Field(
        default=PREDICATE_VOCABULARY_VERSION, min_length=1, max_length=20
    )
    value: AssertionValue
    valid_from: datetime
    valid_to: Optional[datetime] = None
    observed_at: datetime
    source_id: str = Field(min_length=1, max_length=200)
    evidence_ref: str = Field(min_length=1, max_length=300)
    confidence: Optional[ObservationConfidenceProfile] = None
    projector_id: str = Field(min_length=1, max_length=120)
    projector_version: str = Field(min_length=1, max_length=40)
    idempotency_key: str = Field(min_length=1, max_length=300)

    @model_validator(mode="after")
    def validate_assertion(self) -> "Assertion":
        if self.predicate not in ASSERTION_PREDICATES:
            raise ValueError(
                f"predicate {self.predicate!r} outside closed vocabulary "
                f"v{PREDICATE_VOCABULARY_VERSION}"
            )
        if self.valid_to is not None and self.valid_to <= self.valid_from:
            raise ValueError("valid_to must be after valid_from")
        return self

    @property
    def assertion_id(self) -> str:
        return deterministic_id("assertion", f"{self.scope_id}:{self.idempotency_key}")


class ChangeEvent(BaseModel):
    """Derived before->after transition; never edited, only superseded."""

    model_config = ConfigDict(frozen=True, extra="forbid")
    scope_id: str = Field(min_length=1, max_length=200)
    entity_id: str = Field(min_length=1, max_length=200)
    predicate: str = Field(min_length=1, max_length=80)
    before_assertion_id: Optional[str] = Field(default=None, max_length=64)
    after_assertion_id: str = Field(min_length=1, max_length=64)
    delta_number: Optional[float] = None
    changed_at: datetime
    rule_version: str = Field(min_length=1, max_length=40)

    @model_validator(mode="after")
    def validate_change(self) -> "ChangeEvent":
        if self.predicate not in ASSERTION_PREDICATES:
            raise ValueError(f"predicate {self.predicate!r} outside vocabulary")
        if self.delta_number is not None and not isfinite(self.delta_number):
            raise ValueError("delta_number must be finite")
        return self

    @property
    def change_event_id(self) -> str:
        return deterministic_id(
            "change_event",
            f"{self.scope_id}:{self.entity_id}:{self.predicate}:"
            f"{self.before_assertion_id or 'none'}->{self.after_assertion_id}:"
            f"{self.rule_version}",
        )


# ---------------------------------------------------------------------------
# Relation: a second-order assertion between facts. No causality.
# ---------------------------------------------------------------------------


class RelationType(str, Enum):
    PRECEDES = "precedes"
    CO_MOVES_WITH = "co_moves_with"
    CO_MOVES_AGAINST = "co_moves_against"
    CORROBORATES = "corroborates"
    CONTRADICTS = "contradicts"
    SAME_ORIGIN_AS = "same_origin_as"
    AFFECTS_CANDIDATE = "affects_candidate"
    # NOTE: plain "affects" (causality) deliberately does not exist in
    # this criterion; causal claims need their own design.


class RelationStatus(str, Enum):
    CANDIDATE = "candidate"
    SUPPORTED = "supported"
    REFUTED = "refuted"
    EXPIRED = "expired"


class Relation(BaseModel):
    """Auditable link between two facts/assertions/clusters.

    A relation without cited evidence does not exist. Confidence is
    inherited from the weakest link; any null dimension caps the status
    at ``candidate``. ``strength`` is a method output, never a free
    number, so method and version are mandatory.
    """

    model_config = ConfigDict(frozen=True, extra="forbid")
    scope_id: str = Field(min_length=1, max_length=200)
    subject_ref: str = Field(min_length=1, max_length=300)
    relation_type: RelationType
    object_ref: str = Field(min_length=1, max_length=300)
    strength: Optional[float] = None
    method: str = Field(min_length=1, max_length=120)
    method_version: str = Field(min_length=1, max_length=40)
    evidence_refs: tuple[str, ...] = Field(min_length=1, max_length=64)
    window_start: datetime
    window_end: datetime
    confidence: Optional[ObservationConfidenceProfile] = None
    status: RelationStatus = RelationStatus.CANDIDATE
    idempotency_key: str = Field(min_length=1, max_length=300)

    @field_validator("evidence_refs")
    @classmethod
    def validate_evidence(cls, value: tuple[str, ...]) -> tuple[str, ...]:
        if any(not ref.strip() for ref in value):
            raise ValueError("evidence_refs must not contain blank references")
        return value

    @model_validator(mode="after")
    def validate_relation(self) -> "Relation":
        if self.subject_ref == self.object_ref:
            raise ValueError("relation subject and object must differ")
        if self.window_end < self.window_start:
            raise ValueError("window_end must not precede window_start")
        if self.strength is not None and not isfinite(self.strength):
            raise ValueError("strength must be finite")
        if self.status is RelationStatus.SUPPORTED and self._has_null_dimension():
            raise ValueError(
                "supported relation requires all confidence dimensions known; "
                "a null dimension caps status at candidate"
            )
        return self

    def _has_null_dimension(self) -> bool:
        if self.confidence is None:
            return True
        dims = (
            self.confidence.source_reliability,
            self.confidence.observation_confidence,
            self.confidence.identity_match_confidence,
            self.confidence.assertion_confidence,
        )
        return any(dim is None or dim.value is None for dim in dims)

    @property
    def relation_id(self) -> str:
        return deterministic_id("relation", f"{self.scope_id}:{self.idempotency_key}")


def weakest_link_confidence(
    profiles: tuple[ObservationConfidenceProfile, ...],
    *,
    method: str,
    version: str,
) -> ObservationConfidenceProfile:
    """Inherit confidence from the weakest link, per dimension.

    A dimension known in every profile takes the minimum value; a
    dimension unknown anywhere stays null (unknown never averages away).
    """
    if not profiles:
        raise ValueError("at least one profile is required")

    def weakest(name: str) -> Optional[ConfidenceDimension]:
        values = []
        for profile in profiles:
            dim = getattr(profile, name)
            if dim is None or dim.value is None:
                return None
            values.append(dim.value)
        return ConfidenceDimension(value=min(values), method=method, version=version)

    return ObservationConfidenceProfile(
        source_reliability=weakest("source_reliability"),
        observation_confidence=weakest("observation_confidence"),
        identity_match_confidence=weakest("identity_match_confidence"),
        assertion_confidence=weakest("assertion_confidence"),
    )


# ---------------------------------------------------------------------------
# Link evaluation: disconnection is a recorded result, not silence.
# ---------------------------------------------------------------------------


class LinkEvaluationResult(str, Enum):
    NO_LINK_FOUND = "no_link_found"
    INSUFFICIENT_COVERAGE = "insufficient_coverage"
    NOT_EVALUATED = "not_evaluated"


class LinkEvaluation(BaseModel):
    """Negative evaluation with declared coverage of the real flow.

    ``no_link_found`` requires checked sources and positive coverage;
    without them the honest result is ``insufficient_coverage``.
    """

    model_config = ConfigDict(frozen=True, extra="forbid")
    scope_id: str = Field(min_length=1, max_length=200)
    subject_refs: tuple[str, ...] = Field(min_length=1, max_length=64)
    window_start: datetime
    window_end: datetime
    sources_checked: tuple[str, ...] = Field(default=(), max_length=256)
    coverage: float = Field(ge=0.0, le=1.0)
    method: str = Field(min_length=1, max_length=120)
    method_version: str = Field(min_length=1, max_length=40)
    result: LinkEvaluationResult
    evaluated_at: datetime
    idempotency_key: str = Field(min_length=1, max_length=300)

    @model_validator(mode="after")
    def validate_evaluation(self) -> "LinkEvaluation":
        if self.window_end < self.window_start:
            raise ValueError("window_end must not precede window_start")
        if self.result is LinkEvaluationResult.NO_LINK_FOUND:
            if not self.sources_checked:
                raise ValueError("no_link_found requires sources_checked")
            if self.coverage <= 0.0:
                raise ValueError("no_link_found requires positive coverage")
        return self

    @property
    def evaluation_id(self) -> str:
        return deterministic_id(
            "link_evaluation", f"{self.scope_id}:{self.idempotency_key}"
        )


# ---------------------------------------------------------------------------
# Pure deterministic projector: assertions -> current state + change events.
# ---------------------------------------------------------------------------

PROJECTOR_RULE_VERSION = "2"


class CurrentStateEntry(BaseModel):
    """Derived current state for one (entity, predicate) in one scope.

    Contradiction keeps the whole contending set; there is no silent
    winner. ``vigente`` is set only when a single assertion wins by the
    declared temporal rule without an incompatible contender.
    """

    model_config = ConfigDict(frozen=True, extra="forbid")
    scope_id: str
    entity_id: str
    predicate: str
    vigente_assertion_id: Optional[str] = None
    contending_assertion_ids: tuple[str, ...] = ()
    contradicted: bool = False


class ProjectionResult(BaseModel):
    model_config = ConfigDict(frozen=True, extra="forbid")
    current_state: tuple[CurrentStateEntry, ...]
    change_events: tuple[ChangeEvent, ...]
    assertion_ids: tuple[str, ...]


def _confidence_rank(assertion: Assertion) -> float:
    """Tie-break rank: known assertion/source confidence, unknown = -1."""
    profile = assertion.confidence
    if profile is None:
        return -1.0
    for dim in (profile.assertion_confidence, profile.source_reliability):
        if dim is not None and dim.value is not None:
            return dim.value
    return -1.0


def _values_incompatible(a: AssertionValue, b: AssertionValue) -> bool:
    if a.number is not None and b.number is not None:
        return a.number != b.number or a.unit != b.unit
    if a.text is not None and b.text is not None:
        return a.text != b.text
    if a.boolean is not None and b.boolean is not None:
        return a.boolean != b.boolean
    return True


def project_assertions(
    assertions: tuple[Assertion, ...],
    *,
    scope_id: str,
    now: datetime,
    sustaining_source_ids: Optional[frozenset[str]] = None,
) -> ProjectionResult:
    """Project assertions of one scope into current state + change events.

    Declared temporal rule: for each (entity, predicate), assertions are
    ordered by (valid_from, observed_at, confidence rank, assertion_id);
    the vigente candidate is the last one with valid_from <= now and
    valid_to in the future (or open). Assertions from non-sustaining
    (quarantined) sources are evidence only: when
    ``sustaining_source_ids`` is given, they never become vigente and
    never generate change events. A late assertion (older valid_from
    arriving later) joins history without regressing state or rewriting
    events, because ordering is by validity, not arrival. Replay of the
    same set, in any order, yields identical IDs and events.
    """
    if not scope_id:
        raise ValueError("scope_id is required")
    scoped = [a for a in assertions if a.scope_id == scope_id]
    # Idempotent replay: same assertion_id collapses to one.
    by_id: dict[str, Assertion] = {}
    for assertion in scoped:
        by_id.setdefault(assertion.assertion_id, assertion)
    unique = list(by_id.values())

    def sustaining(a: Assertion) -> bool:
        return sustaining_source_ids is None or a.source_id in sustaining_source_ids

    groups: dict[tuple[str, str], list[Assertion]] = {}
    for assertion in unique:
        groups.setdefault((assertion.entity_id, assertion.predicate), []).append(
            assertion
        )

    entries: list[CurrentStateEntry] = []
    events: list[ChangeEvent] = []
    for (entity_id, predicate), group in sorted(groups.items()):
        ordered = sorted(
            group,
            key=lambda a: (
                a.valid_from,
                a.observed_at,
                _confidence_rank(a),
                a.assertion_id,
            ),
        )
        # Change events along the sustaining timeline, in validity order.
        previous: Optional[Assertion] = None
        for assertion in ordered:
            if not sustaining(assertion):
                continue
            if previous is not None and not _values_incompatible(
                previous.value, assertion.value
            ):
                previous = assertion
                continue
            delta = None
            if (
                previous is not None
                and previous.value.number is not None
                and assertion.value.number is not None
                and previous.value.unit == assertion.value.unit
            ):
                delta = round(assertion.value.number - previous.value.number, 10)
            events.append(
                ChangeEvent(
                    scope_id=scope_id,
                    entity_id=entity_id,
                    predicate=predicate,
                    before_assertion_id=(
                        previous.assertion_id if previous is not None else None
                    ),
                    after_assertion_id=assertion.assertion_id,
                    delta_number=delta,
                    changed_at=assertion.valid_from,
                    rule_version=PROJECTOR_RULE_VERSION,
                )
            )
            previous = assertion

        # Current state at `now`.
        active = [
            a
            for a in ordered
            if sustaining(a)
            and a.valid_from <= now
            and (a.valid_to is None or a.valid_to > now)
        ]
        if not active:
            entries.append(
                CurrentStateEntry(
                    scope_id=scope_id, entity_id=entity_id, predicate=predicate
                )
            )
            continue
        # Decision 27/12/2026: temporal conflict IS contradiction. All
        # simultaneously active assertions contend; a newer valid_from
        # never silently wins over an incompatible still-active value.
        contenders = active
        contradicted = any(
            _values_incompatible(a.value, b.value)
            for i, a in enumerate(contenders)
            for b in contenders[i + 1 :]
        )
        vigente = None
        if not contradicted:
            vigente = max(
                contenders,
                key=lambda a: (
                    a.valid_from,
                    _confidence_rank(a),
                    a.observed_at,
                    a.assertion_id,
                ),
            ).assertion_id
        entries.append(
            CurrentStateEntry(
                scope_id=scope_id,
                entity_id=entity_id,
                predicate=predicate,
                vigente_assertion_id=vigente,
                contending_assertion_ids=tuple(
                    sorted(a.assertion_id for a in contenders)
                ),
                contradicted=contradicted,
            )
        )

    events_sorted = tuple(
        sorted(events, key=lambda e: (e.changed_at, e.change_event_id))
    )
    return ProjectionResult(
        current_state=tuple(entries),
        change_events=events_sorted,
        assertion_ids=tuple(sorted(by_id)),
    )


# ---------------------------------------------------------------------------
# Slice 4: deterministic cluster judge (no LLM in the path).
# ---------------------------------------------------------------------------

JUDGE_METHOD = "deterministic-cluster-judge"
JUDGE_VERSION = "1"
SUPPORTED_MIN_SUSTAINING_ORIGINS = 2


class ClusterJudgement(BaseModel):
    model_config = ConfigDict(frozen=True, extra="forbid")
    status: RelationStatus
    contradicted: bool
    sustaining_origin_count: int
    assertion_ids: tuple[str, ...]
    method: str = JUDGE_METHOD
    method_version: str = JUDGE_VERSION


def judge_cluster(
    assertions: tuple[Assertion, ...],
    *,
    sustaining_origin_count: int,
    has_counterevidence: bool = False,
) -> ClusterJudgement:
    """Judge one (entity, predicate) cluster deterministically.

    supported requires: no incompatible active values, no
    counterevidence, at least SUPPORTED_MIN_SUSTAINING_ORIGINS
    independent sustaining (non-quarantined) origins, and every
    confidence dimension known with a declared method on every
    assertion. Anything else stays candidate with evidence preserved;
    incompatible values mark contradicted, never a silent winner.
    """
    if sustaining_origin_count < 0:
        raise ValueError("sustaining_origin_count must be >= 0")
    contradicted = any(
        _values_incompatible(a.value, b.value)
        for i, a in enumerate(assertions)
        for b in assertions[i + 1 :]
    )
    dims_known = bool(assertions) and all(
        a.confidence is not None
        and all(
            dim is not None and dim.value is not None
            for dim in (
                a.confidence.source_reliability,
                a.confidence.observation_confidence,
                a.confidence.identity_match_confidence,
                a.confidence.assertion_confidence,
            )
        )
        for a in assertions
    )
    supported = (
        not contradicted
        and not has_counterevidence
        and sustaining_origin_count >= SUPPORTED_MIN_SUSTAINING_ORIGINS
        and dims_known
    )
    return ClusterJudgement(
        status=RelationStatus.SUPPORTED if supported else RelationStatus.CANDIDATE,
        contradicted=contradicted,
        sustaining_origin_count=sustaining_origin_count,
        assertion_ids=tuple(sorted(a.assertion_id for a in assertions)),
    )
