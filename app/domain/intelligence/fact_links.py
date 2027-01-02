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

import hashlib
import hmac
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


class ChainStatus(str, Enum):
    """Whether a source chain (agency/aggregator) is declared.

    ``declared`` only with curated evidence (owner decision
    2026-12-27: map starts empty, never inferred from the domain).
    ``unknown`` is honest absence: it reduces corroboration weight
    and never sustains ``supported`` alone (Buffy audit F1), but it
    does not exclude the source from counting as evidence.
    """

    DECLARED = "declared"
    UNKNOWN = "unknown"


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
    # Source chain (agency/aggregator) for corroboration
    # independence (approved design 27/12/2026, completed same day):
    # declared only from the curated evidence map, never inferred
    # from the domain; unknown carries the policy method/version
    # that looked and found nothing, so absence is auditable.
    chain_id: Optional[str] = Field(default=None, min_length=1, max_length=200)
    chain_status: ChainStatus = ChainStatus.UNKNOWN
    chain_method: Optional[str] = Field(default=None, min_length=1, max_length=80)
    chain_version: Optional[str] = Field(default=None, min_length=1, max_length=20)

    @model_validator(mode="after")
    def validate_quarantine_start(self) -> "SourceRecord":
        if self.last_seen_at < self.first_seen_at:
            raise ValueError("last_seen_at must not precede first_seen_at")
        if self.source_class is SourceClass.UNKNOWN and not self.quarantined:
            raise ValueError("unknown-class source must start quarantined (B1)")
        if self.chain_status is ChainStatus.DECLARED:
            if not (self.chain_id and self.chain_method and self.chain_version):
                raise ValueError(
                    "declared chain requires chain_id, chain_method and "
                    "chain_version (curated evidence, never inferred)"
                )
        elif self.chain_id is not None:
            raise ValueError("unknown chain must not carry a chain_id")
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
# Slice 4: approved confidence methods + deterministic cluster judge.
# Design approved by the owner 27/12/2026 (Claude review + decisions):
# two independent origins with source-chain independence, same agency
# counts once, HMAC rotation with audited re-hash. Pure contract only;
# persistence/production stay behind the owner's DDL gate.
# ---------------------------------------------------------------------------

JUDGE_METHOD = "deterministic-cluster-judge"
# v2 (Buffy audit F1, owner decision 27/12/2026): unknown chain
# reduces confidence and never sustains supported on its own;
# supported requires declared, distinct chains.
JUDGE_VERSION = "2"
# Declared policy, versioned: supported needs at least this many
# independent sustaining origin groups with declared distinct
# chains (after chain grouping).
SUPPORTED_MIN_SUSTAINING_ORIGINS = 2
CORROBORATION_POLICY_VERSION = "1"

IDENTITY_METHOD = "identity-namespace-match"
IDENTITY_METHOD_VERSION = "1"
ASSERTION_METHOD = "assertion-independent-corroboration"
ASSERTION_METHOD_VERSION = "1"
# Undeclared chain: independent, but each group weighs half in the
# corroboration value (declared policy, not a measurement).
UNDECLARED_CHAIN_WEIGHT = 0.5


class IdentityMatchResult(BaseModel):
    """Result of identity-namespace-match v1; null never merges."""

    model_config = ConfigDict(frozen=True, extra="forbid")
    dimension: Optional[ConfidenceDimension] = None
    canonical_key: Optional[str] = None
    is_candidate: bool = False
    reason: str


def evaluate_identity_match(
    *,
    scope_id: str,
    namespace: str,
    normalized_value: str,
    allowlisted_namespaces: frozenset[str],
    candidate_count: int,
    official_identifier: bool,
    sensitive: bool = False,
    hmac_key: Optional[bytes] = None,
    hmac_key_version: Optional[str] = None,
) -> IdentityMatchResult:
    """identity-namespace-match v1 (ADR-007 section 11.4).

    1.0 only for an official identifier in an allowlisted namespace
    whose canonical key is unique in scope. Name/position/score
    matches are candidates with null. Sensitive or low-entropy
    identifiers exist only as HMAC digests; without an active key
    the result is null and nothing is persisted in clear. The key
    is used in memory only and never stored in the result.
    """
    if namespace not in allowlisted_namespaces:
        return IdentityMatchResult(reason="namespace_not_allowlisted")
    if not official_identifier:
        return IdentityMatchResult(is_candidate=True, reason="non_official_match")
    if candidate_count != 1:
        return IdentityMatchResult(reason="ambiguous_cardinality")
    if sensitive:
        if not hmac_key or not hmac_key_version:
            return IdentityMatchResult(reason="hmac_key_unavailable")
        digest = hmac.new(
            hmac_key,
            f"{namespace}||{normalized_value}".encode("utf-8"),
            hashlib.sha256,
        ).hexdigest()
        canonical = f"hmac:{hmac_key_version}:{scope_id}:{namespace}:{digest}"
    else:
        canonical = f"{scope_id}:{namespace}:{normalized_value}"
    return IdentityMatchResult(
        dimension=ConfidenceDimension(
            value=1.0, method=IDENTITY_METHOD, version=IDENTITY_METHOD_VERSION
        ),
        canonical_key=canonical,
        reason="official_unique_match",
    )


class HmacRotationProof(BaseModel):
    model_config = ConfigDict(frozen=True, extra="forbid")
    rehashed_count: int
    expected_count: int
    missing_count: int
    retire_old_key_allowed: bool


def prove_hmac_rotation(
    *, expected_canonical_keys: frozenset[str], rehashed_canonical_keys: frozenset[str]
) -> HmacRotationProof:
    """Rotation retires the old key only after audited re-hash proof.

    Re-hash runs in batch from the source identifiers (digests cannot
    be re-derived from digests); the old key retires only when every
    expected record has a new-key digest. No silent link breakage.
    """
    missing = len(expected_canonical_keys - rehashed_canonical_keys)
    return HmacRotationProof(
        rehashed_count=len(rehashed_canonical_keys),
        expected_count=len(expected_canonical_keys),
        missing_count=missing,
        retire_old_key_allowed=missing == 0 and bool(expected_canonical_keys),
    )


class OriginEvidence(BaseModel):
    """One asserting origin for corroboration grouping."""

    model_config = ConfigDict(frozen=True, extra="forbid")
    origin_id: str = Field(min_length=1, max_length=300)
    chain_id: Optional[str] = Field(default=None, min_length=1, max_length=200)
    can_sustain: bool = False


def independent_origin_groups(
    origins: tuple[OriginEvidence, ...],
) -> tuple[int, float]:
    """(group count, effective weight) after chain grouping.

    Same declared chain (agency/aggregator) counts once. Quarantined
    origins never enter. Undeclared chains are independent groups
    with UNDECLARED_CHAIN_WEIGHT in the effective weight.
    """
    groups: dict[str, bool] = {}  # group key -> declared?
    for origin in origins:
        if not origin.can_sustain:
            continue
        if origin.chain_id:
            groups[f"chain:{origin.chain_id}"] = True
        else:
            groups.setdefault(f"origin:{origin.origin_id}", False)
    weight = sum(1.0 if declared else UNDECLARED_CHAIN_WEIGHT
                 for declared in groups.values())
    return len(groups), weight


def assertion_confidence_dimension(
    *,
    origins: tuple[OriginEvidence, ...],
    has_declared_validity: bool,
    has_sustaining_counterevidence: bool,
    identity_known: bool,
) -> Optional[ConfidenceDimension]:
    """assertion-independent-corroboration v1.

    Null without a sustaining origin, without declared validity,
    with sustaining counterevidence, or when identity is unknown
    (an assertion about an unidentified entity inherits nothing).
    Value is the declared policy n_eff/(n_eff+1) over independent
    sustaining origin groups; republications add nothing because
    grouping is by origin/chain, not by item.
    """
    if not has_declared_validity or has_sustaining_counterevidence:
        return None
    if not identity_known:
        return None
    groups, weight = independent_origin_groups(origins)
    if groups == 0:
        return None
    return ConfidenceDimension(
        value=weight / (weight + 1.0),
        method=ASSERTION_METHOD,
        version=ASSERTION_METHOD_VERSION,
    )


class ClusterJudgement(BaseModel):
    model_config = ConfigDict(frozen=True, extra="forbid")
    status: RelationStatus
    contradicted: bool
    sustaining_origin_count: int
    # F1: only declared distinct chains can sustain supported.
    # Unknown-chain origins are named here, count with reduced
    # weight in assertion_confidence, and never sustain alone.
    declared_chain_origin_count: int = 0
    unknown_chain_origin_ids: tuple[str, ...] = ()
    assertion_ids: tuple[str, ...]
    # Quarantined contenders are recorded, never silent and never
    # enough to mark contradicted on their own.
    quarantined_contender_ids: tuple[str, ...] = ()
    assertion_confidence: Optional[ConfidenceDimension] = None
    method: str = JUDGE_METHOD
    method_version: str = JUDGE_VERSION


def judge_cluster(
    assertions: tuple[Assertion, ...],
    *,
    sustaining_origin_count: int = 0,
    origins: tuple[OriginEvidence, ...] = (),
    sustaining_source_ids: Optional[frozenset[str]] = None,
    has_counterevidence: bool = False,
) -> ClusterJudgement:
    """Judge one (entity, predicate) cluster deterministically.

    supported requires: no incompatible values among sustaining
    assertions, no sustaining counterevidence, at least
    SUPPORTED_MIN_SUSTAINING_ORIGINS independent sustaining origin
    groups with declared distinct chains, identity known
    with a declared method on every sustaining assertion, and a
    computed assertion_confidence. Unknown-chain origins count
    with reduced weight and are named in the judgement, but never
    sustain supported on their own (owner decision 27/12/2026,
    Buffy audit F1); a count-only caller proves no declared chain,
    so it can never reach supported. Temporal conflict is
    contradiction; valid_from never breaks the tie. Anything else
    stays candidate with evidence preserved.
    """
    if sustaining_origin_count < 0:
        raise ValueError("sustaining_origin_count must be >= 0")
    if origins:
        group_count, _ = independent_origin_groups(origins)
        declared_chain_count = len({
            origin.chain_id for origin in origins
            if origin.can_sustain and origin.chain_id
        })
        unknown_chain_ids = tuple(sorted({
            origin.origin_id for origin in origins
            if origin.can_sustain and not origin.chain_id
        }))
    else:
        group_count = sustaining_origin_count
        declared_chain_count = 0
        unknown_chain_ids = ()
    sustaining = tuple(
        a for a in assertions
        if sustaining_source_ids is None or a.source_id in sustaining_source_ids
    )
    quarantined = tuple(
        a for a in assertions
        if sustaining_source_ids is not None
        and a.source_id not in sustaining_source_ids
    )
    contradicted = has_counterevidence or any(
        _values_incompatible(a.value, b.value)
        for i, a in enumerate(sustaining)
        for b in sustaining[i + 1:]
    )
    quarantined_contenders = tuple(sorted(
        a.assertion_id for a in quarantined
        if any(_values_incompatible(a.value, b.value) for b in sustaining)
    ))
    identity_known = bool(sustaining) and all(
        a.confidence is not None
        and a.confidence.identity_match_confidence is not None
        and a.confidence.identity_match_confidence.value is not None
        for a in sustaining
    )
    other_dims_known = bool(sustaining) and all(
        a.confidence is not None
        and a.confidence.source_reliability is not None
        and a.confidence.source_reliability.value is not None
        and a.confidence.observation_confidence is not None
        and a.confidence.observation_confidence.value is not None
        for a in sustaining
    )
    computed = assertion_confidence_dimension(
        origins=origins,
        has_declared_validity=bool(sustaining),
        has_sustaining_counterevidence=contradicted,
        identity_known=identity_known,
    ) if origins else None
    if not origins and identity_known and not contradicted and group_count:
        # Count-only callers: declared policy value over the count,
        # treated as undeclared-chain weight per origin.
        weight = group_count * UNDECLARED_CHAIN_WEIGHT
        computed = ConfidenceDimension(
            value=weight / (weight + 1.0),
            method=ASSERTION_METHOD,
            version=ASSERTION_METHOD_VERSION,
        )
    supported = (
        not contradicted
        and declared_chain_count >= SUPPORTED_MIN_SUSTAINING_ORIGINS
        and identity_known
        and other_dims_known
        and computed is not None
    )
    return ClusterJudgement(
        status=RelationStatus.SUPPORTED if supported else RelationStatus.CANDIDATE,
        contradicted=contradicted,
        sustaining_origin_count=group_count,
        declared_chain_origin_count=declared_chain_count,
        unknown_chain_origin_ids=unknown_chain_ids,
        assertion_ids=tuple(sorted(a.assertion_id for a in assertions)),
        quarantined_contender_ids=quarantined_contenders,
        assertion_confidence=computed,
    )
