"""Producer confidence policy tests (ADR-007 §2.3, approved 2026-12-26).

USGS and NASA EONET declare source_reliability=0.95
(official-public-feed v1); observation_confidence is weighted record
completeness; identity/assertion stay null. The profile must survive
the JSONB payload round-trip and keep ingestion replay idempotent.
"""

from __future__ import annotations

import pytest

from app.domain.intelligence.confidence_policy import (
    observation_completeness,
    producer_confidence_profile,
)
from app.domain.intelligence.contracts import (
    IntelligenceObservation,
    semantic_observation_hash,
)
from app.domain.intelligence.event_observations import (
    convert_event_to_observation,
)
from app.domain.intelligence.source_scope_policy import (
    ScopeClass,
    ScopeReference,
)
from app.domain.intelligence.world_model_repository import (
    source_event_idempotency_key,
)
from tests.domain.test_event_observations import eonet_event, usgs_event


@pytest.mark.parametrize("event_factory", [usgs_event, eonet_event])
def test_both_sources_declare_official_public_feed_reliability(event_factory):
    observation = convert_event_to_observation(event_factory())
    assert observation is not None
    profile = observation.confidence
    assert profile is not None
    assert profile.source_reliability.value == 0.95
    assert profile.source_reliability.method == "official-public-feed"
    assert profile.source_reliability.version == "1"
    # Complete fixture records score exactly 1.0.
    assert profile.observation_confidence.value == 1.0
    assert (
        profile.observation_confidence.method
        == "weighted-record-completeness"
    )
    assert profile.observation_confidence.version == "1"
    # Not scored yet: unknown stays null, never invented.
    assert profile.identity_match_confidence is None
    assert profile.assertion_confidence is None


@pytest.mark.parametrize(
    ("overrides", "expected"),
    [
        ({}, 1.0),
        ({"location": None}, 0.75),
        ({"magnitude": None}, 0.75),  # magnitude + its unit credit
        ({"magnitude_unit": None}, 0.95),
        ({"location": None, "magnitude": None}, 0.50),
        ({"location": None, "magnitude_unit": None}, 0.70),
    ],
)
def test_usgs_completeness_formula(overrides, expected):
    assert observation_completeness(usgs_event(**overrides)) == expected


@pytest.mark.parametrize(
    ("overrides", "expected"),
    [
        ({}, 1.0),
        ({"location": None}, 0.70),
        ({"summary": None}, 0.80),
        ({"summary": "   "}, 0.80),
        ({"location": None, "summary": None}, 0.50),
    ],
)
def test_eonet_completeness_formula(overrides, expected):
    assert observation_completeness(eonet_event(**overrides)) == expected


def test_magnitude_unit_alone_earns_no_credit():
    event = usgs_event(magnitude=None, magnitude_unit="magnitude")
    assert observation_completeness(event) == 0.75


def test_no_policy_no_invented_score():
    event = usgs_event(source_id="gdelt")
    assert producer_confidence_profile(event) is None
    with pytest.raises(ValueError):
        observation_completeness(event)


def test_profile_survives_jsonb_payload_round_trip():
    observation = convert_event_to_observation(
        usgs_event(location=None)
    )
    payload = observation.model_dump(mode="json")
    assert payload["confidence"]["source_reliability"]["value"] == 0.95
    restored = IntelligenceObservation.model_validate(payload)
    assert restored == observation
    assert restored.confidence.observation_confidence.value == 0.75
    assert semantic_observation_hash(restored) == semantic_observation_hash(
        observation
    )


def test_replay_with_confidence_is_idempotent():
    scope = ScopeReference(
        scope_class=ScopeClass.GLOBAL, scope_id="global-public"
    )
    first = convert_event_to_observation(usgs_event())
    replay = convert_event_to_observation(usgs_event())
    assert first.observation_id == replay.observation_id
    assert semantic_observation_hash(first) == semantic_observation_hash(
        replay
    )
    assert source_event_idempotency_key(
        scope, first
    ) == source_event_idempotency_key(scope, replay)


def test_confidence_change_is_new_claim_not_conflict():
    # A completeness change changes the content-addressed id, so the
    # scoped idempotency key differs: new snapshot claim, never an
    # idempotency conflict against the previous profile.
    scope = ScopeReference(
        scope_class=ScopeClass.GLOBAL, scope_id="global-public"
    )
    complete = convert_event_to_observation(usgs_event())
    degraded = convert_event_to_observation(usgs_event(location=None))
    assert complete.observation_id != degraded.observation_id
    assert source_event_idempotency_key(
        scope, complete
    ) != source_event_idempotency_key(scope, degraded)
