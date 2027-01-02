"""WM-FACT-LINKS-01 slice 1: domain contracts + pure projector.

Covers design acceptance items 1, 4, 5, 6, 7, 10 at the pure level and
the B1 source-class policy (unknown source starts 0.20, quarantined).
"""

from datetime import datetime, timedelta, timezone

import pytest
from pydantic import ValidationError

from app.domain.intelligence.contracts import (
    ConfidenceDimension,
    ObservationConfidenceProfile,
)
from app.domain.intelligence.fact_links import (
    Assertion,
    AssertionValue,
    LinkEvaluation,
    LinkEvaluationResult,
    Relation,
    RelationStatus,
    RelationType,
    SourceClass,
    SourceRecord,
    project_assertions,
    source_class_reliability,
    source_id_for_domain,
    weakest_link_confidence,
    SOURCE_CLASS_DEFAULT_RELIABILITY,
    SOURCE_CLASS_RELIABILITY_CEILING,
)

T0 = datetime(2026, 12, 26, 12, 0, tzinfo=timezone.utc)
SCOPE = "global:news"


def make_assertion(**overrides) -> Assertion:
    base = dict(
        scope_id=SCOPE,
        entity_id="commodity:oil-brent",
        predicate="price",
        value=AssertionValue(number=80.0, unit="USD"),
        valid_from=T0,
        observed_at=T0,
        source_id="src:example.com",
        evidence_ref="news:item-1",
        projector_id="fact-links-projector",
        projector_version="1",
        idempotency_key="a-1",
    )
    base.update(overrides)
    return Assertion(**base)


def full_profile(value=0.8) -> ObservationConfidenceProfile:
    dim = ConfidenceDimension(value=value, method="m", version="1")
    return ObservationConfidenceProfile(
        source_reliability=dim,
        observation_confidence=dim,
        identity_match_confidence=dim,
        assertion_confidence=dim,
    )


# --- B1 source-class policy -------------------------------------------------


def test_unknown_source_starts_020_quarantined():
    dim = source_class_reliability(SourceClass.UNKNOWN)
    assert dim.value == 0.20
    assert dim.method == "source-class-default"
    assert dim.version == "1"
    record = SourceRecord(
        source_id=source_id_for_domain("www.SomeBlog.example"),
        domain="someblog.example",
        first_seen_at=T0,
        last_seen_at=T0,
    )
    assert record.source_id == "src:someblog.example"
    assert record.source_class is SourceClass.UNKNOWN
    assert record.quarantined is True
    assert record.can_sustain is False
    assert record.reliability.value == 0.20


def test_class_defaults_and_ceilings():
    assert SOURCE_CLASS_DEFAULT_RELIABILITY[SourceClass.OFFICIAL] == 0.90
    assert SOURCE_CLASS_DEFAULT_RELIABILITY[SourceClass.ESTABLISHED_MEDIA] == 0.60
    assert SOURCE_CLASS_DEFAULT_RELIABILITY[SourceClass.AGGREGATOR] == 0.50
    assert SOURCE_CLASS_DEFAULT_RELIABILITY[SourceClass.SOCIAL] == 0.30
    for cls, default in SOURCE_CLASS_DEFAULT_RELIABILITY.items():
        assert default < SOURCE_CLASS_RELIABILITY_CEILING[cls] <= 1.0
    # Social can never outrank established media by volume alone.
    assert (
        SOURCE_CLASS_RELIABILITY_CEILING[SourceClass.SOCIAL]
        <= SOURCE_CLASS_DEFAULT_RELIABILITY[SourceClass.ESTABLISHED_MEDIA]
    )


def test_unknown_source_cannot_start_unquarantined():
    with pytest.raises(ValidationError):
        SourceRecord(
            source_id="src:x.example",
            domain="x.example",
            source_class=SourceClass.UNKNOWN,
            first_seen_at=T0,
            last_seen_at=T0,
            quarantined=False,
        )


# --- Fail-closed validations ------------------------------------------------


def test_predicate_outside_vocabulary_rejected():
    with pytest.raises(ValidationError):
        make_assertion(predicate="vibes")


def test_scope_required_everywhere():
    with pytest.raises(ValidationError):
        make_assertion(scope_id="")
    with pytest.raises(ValidationError):
        Relation(
            scope_id="",
            subject_ref="a",
            relation_type=RelationType.PRECEDES,
            object_ref="b",
            method="temporal-precedence",
            method_version="1",
            evidence_refs=("news:1",),
            window_start=T0,
            window_end=T0,
            idempotency_key="r-1",
        )


def test_relation_without_evidence_rejected_item7():
    with pytest.raises(ValidationError):
        Relation(
            scope_id=SCOPE,
            subject_ref="cluster:war",
            relation_type=RelationType.AFFECTS_CANDIDATE,
            object_ref="cluster:oil",
            method="llm-proposal",
            method_version="1",
            evidence_refs=(),
            window_start=T0,
            window_end=T0 + timedelta(hours=1),
            idempotency_key="r-2",
        )


def test_causality_not_in_vocabulary():
    assert "affects" not in {t.value for t in RelationType}
    with pytest.raises(ValidationError):
        Relation(
            scope_id=SCOPE,
            subject_ref="a",
            relation_type="affects",
            object_ref="b",
            method="m",
            method_version="1",
            evidence_refs=("news:1",),
            window_start=T0,
            window_end=T0,
            idempotency_key="r-3",
        )


def test_supported_relation_with_null_dimension_rejected():
    with pytest.raises(ValidationError):
        Relation(
            scope_id=SCOPE,
            subject_ref="a",
            relation_type=RelationType.CO_MOVES_WITH,
            object_ref="b",
            method="co-movement",
            method_version="1",
            evidence_refs=("news:1",),
            window_start=T0,
            window_end=T0,
            confidence=ObservationConfidenceProfile(
                source_reliability=ConfidenceDimension(
                    value=0.6, method="source-class-default", version="1"
                )
            ),
            status=RelationStatus.SUPPORTED,
            idempotency_key="r-4",
        )


def test_weakest_link_confidence_null_stays_null():
    strong = full_profile(0.9)
    partial = ObservationConfidenceProfile(
        source_reliability=ConfidenceDimension(value=0.2, method="m", version="1")
    )
    merged = weakest_link_confidence(
        (strong, partial), method="weakest-link", version="1"
    )
    assert merged.source_reliability.value == 0.2
    assert merged.assertion_confidence is None


def test_disconnection_requires_coverage():
    with pytest.raises(ValidationError):
        LinkEvaluation(
            scope_id=SCOPE,
            subject_refs=("cluster:a", "cluster:b"),
            window_start=T0,
            window_end=T0 + timedelta(hours=72),
            sources_checked=(),
            coverage=0.0,
            method="link-scan",
            method_version="1",
            result=LinkEvaluationResult.NO_LINK_FOUND,
            evaluated_at=T0,
            idempotency_key="e-1",
        )
    honest = LinkEvaluation(
        scope_id=SCOPE,
        subject_refs=("cluster:a",),
        window_start=T0,
        window_end=T0 + timedelta(hours=72),
        sources_checked=(),
        coverage=0.0,
        method="link-scan",
        method_version="1",
        result=LinkEvaluationResult.INSUFFICIENT_COVERAGE,
        evaluated_at=T0,
        idempotency_key="e-2",
    )
    assert honest.result is LinkEvaluationResult.INSUFFICIENT_COVERAGE


# --- Projector: acceptance items 1, 4, 5, 6, 10 ------------------------------


def test_replay_idempotent_item1():
    a = make_assertion()
    once = project_assertions((a,), scope_id=SCOPE, now=T0)
    twice = project_assertions((a, a, a), scope_id=SCOPE, now=T0)
    assert once == twice
    assert len(once.assertion_ids) == 1


def test_value_change_event_item4():
    a = make_assertion()
    b = make_assertion(
        value=AssertionValue(number=85.5, unit="USD"),
        valid_from=T0 + timedelta(hours=2),
        observed_at=T0 + timedelta(hours=2),
        evidence_ref="news:item-2",
        idempotency_key="a-2",
    )
    result = project_assertions((a, b), scope_id=SCOPE, now=T0 + timedelta(hours=3))
    assert len(result.change_events) == 2
    change = result.change_events[1]
    assert change.before_assertion_id == a.assertion_id
    assert change.after_assertion_id == b.assertion_id
    assert change.delta_number == 5.5
    entry = result.current_state[0]
    # Decision 27/12/2026: both still active with incompatible values
    # is contradiction, even with different valid_from; the change
    # event above records the transition, no silent winner.
    assert entry.vigente_assertion_id is None
    assert entry.contradicted is True
    assert set(entry.contending_assertion_ids) == {a.assertion_id, b.assertion_id}


def test_conflict_preserved_no_silent_winner_item5():
    a = make_assertion()
    b = make_assertion(
        value=AssertionValue(number=91.0, unit="USD"),
        source_id="src:other.example",
        evidence_ref="news:item-3",
        idempotency_key="a-3",
    )
    result = project_assertions((a, b), scope_id=SCOPE, now=T0)
    entry = result.current_state[0]
    assert entry.contradicted is True
    assert entry.vigente_assertion_id is None
    assert set(entry.contending_assertion_ids) == {a.assertion_id, b.assertion_id}


def test_late_assertion_does_not_regress_item6():
    current = make_assertion(
        value=AssertionValue(number=85.0, unit="USD"),
        valid_from=T0 + timedelta(hours=5),
        observed_at=T0 + timedelta(hours=5),
        idempotency_key="a-5",
    )
    late = make_assertion(
        value=AssertionValue(number=70.0, unit="USD"),
        valid_from=T0,
        observed_at=T0 + timedelta(hours=9),
        evidence_ref="news:late",
        idempotency_key="a-late",
    )
    result = project_assertions(
        (current, late), scope_id=SCOPE, now=T0 + timedelta(hours=10)
    )
    entry = result.current_state[0]
    # Both active and incompatible: contradiction, no silent winner
    # (decision 27/12/2026), even though one arrived late.
    assert entry.vigente_assertion_id is None
    assert entry.contradicted is True
    # History ordered by validity: 70 -> 85, never rewritten by arrival.
    assert [e.delta_number for e in result.change_events] == [None, 15.0]


def test_rebuild_deterministic_any_order_item10():
    assertions = tuple(
        make_assertion(
            value=AssertionValue(number=80.0 + i, unit="USD"),
            valid_from=T0 + timedelta(hours=i),
            observed_at=T0 + timedelta(hours=i),
            evidence_ref=f"news:item-{i}",
            idempotency_key=f"a-{i}",
        )
        for i in range(5)
    )
    forward = project_assertions(assertions, scope_id=SCOPE, now=T0 + timedelta(days=1))
    reversed_order = project_assertions(
        tuple(reversed(assertions)), scope_id=SCOPE, now=T0 + timedelta(days=1)
    )
    assert forward == reversed_order


def test_quarantined_source_never_vigente():
    quarantined = make_assertion(source_id="src:newblog.example")
    result = project_assertions(
        (quarantined,),
        scope_id=SCOPE,
        now=T0,
        sustaining_source_ids=frozenset({"src:example.com"}),
    )
    entry = result.current_state[0]
    assert entry.vigente_assertion_id is None
    assert result.change_events == ()
    # Evidence is still registered, just sustains nothing.
    assert result.assertion_ids == (quarantined.assertion_id,)


def test_scope_isolation():
    other = make_assertion(scope_id="tenant:other", idempotency_key="a-other")
    result = project_assertions((other,), scope_id=SCOPE, now=T0)
    assert result.assertion_ids == ()
    assert result.current_state == ()
