"""C1-CONFIDENCE-EVIDENCE-CONTRACT-01 acceptance tests (ADR-007 section 2.3).

Four independent confidence dimensions, finite in [0, 1], method and
version for every known value, unknown stays null, no invented scores,
no DDL. The semantic hash must preserve legacy hashes when confidence
is absent/null and change when an explicit profile is declared.
"""

import json
import math
from datetime import datetime, timezone

import pytest
from pydantic import ValidationError

from app.domain.intelligence.contracts import (
    ConfidenceDimension,
    IntelligenceEvidence,
    IntelligenceObservation,
    ObservationConfidenceProfile,
    semantic_observation_hash,
)

NOW = datetime(2026, 12, 6, 17, 0, tzinfo=timezone.utc)
# Golden hash of the fixture below computed on main 3b573752, before the
# confidence field existed. A null profile must keep producing it.
LEGACY_HASH = "e4d81ede7c6af718c9b715c4080687647d4cbdcc134b36d6edce3e61b76c94ae"


def observation(**overrides):
    payload = dict(
        observation_id="radar-a:aircraft-01",
        source_id="radar-a",
        entity_type="aircraft",
        entity_id="aircraft-01",
        observed_at=NOW,
        attributes={"speed_mps": 120.5, "grounded": False},
        evidence=(
            IntelligenceEvidence(
                source_id="radar-a",
                source_name="Radar A",
                url="https://radar.example/aircraft/01",
                collected_at=NOW,
                license_or_terms="fixture",
            ),
        ),
    )
    payload.update(overrides)
    return IntelligenceObservation(**payload)


def known(value=0.8):
    return ConfidenceDimension(
        value=value, method="provider_declared", version="1"
    )


def test_absent_confidence_is_null_and_preserves_legacy_hash():
    obs = observation()
    assert obs.confidence is None
    assert semantic_observation_hash(obs) == LEGACY_HASH


def test_explicit_null_confidence_preserves_legacy_hash():
    obs = observation(confidence=None)
    assert semantic_observation_hash(obs) == LEGACY_HASH


def test_legacy_payload_without_confidence_key_round_trips():
    payload = observation().model_dump(mode="json")
    payload.pop("confidence", None)
    restored = IntelligenceObservation.model_validate(
        json.loads(json.dumps(payload))
    )
    assert restored.confidence is None
    assert semantic_observation_hash(restored) == LEGACY_HASH


def test_explicit_profile_changes_semantic_hash():
    plain = observation()
    scored = observation(
        confidence=ObservationConfidenceProfile(observation_confidence=known())
    )
    assert semantic_observation_hash(scored) != semantic_observation_hash(plain)


def test_changing_a_dimension_value_changes_hash():
    first = observation(
        confidence=ObservationConfidenceProfile(observation_confidence=known(0.8))
    )
    second = observation(
        confidence=ObservationConfidenceProfile(observation_confidence=known(0.7))
    )
    assert semantic_observation_hash(first) != semantic_observation_hash(second)


def test_all_unknown_profile_is_explicit_and_distinct_from_absent():
    obs = observation(confidence=ObservationConfidenceProfile())
    assert obs.confidence is not None
    assert obs.confidence.source_reliability is None
    assert semantic_observation_hash(obs) != LEGACY_HASH


def test_four_dimensions_are_independent():
    profile = ObservationConfidenceProfile(
        source_reliability=known(0.9),
        observation_confidence=known(0.8),
        identity_match_confidence=ConfidenceDimension(),
        assertion_confidence=None,
    )
    assert profile.schema_version == 1
    assert profile.source_reliability.value == 0.9
    assert profile.observation_confidence.value == 0.8
    assert profile.identity_match_confidence.value is None
    assert profile.assertion_confidence is None


def test_unknown_dimension_is_fully_null():
    dimension = ConfidenceDimension()
    assert dimension.value is None
    assert dimension.method is None
    assert dimension.version is None


@pytest.mark.parametrize("value", [0, 0.0, 0.5, 1, 1.0])
def test_boundary_values_accepted(value):
    assert known(value).value == float(value)


@pytest.mark.parametrize(
    "value", [-0.1, 1.1, math.nan, math.inf, -math.inf, True, False, "0.5"]
)
def test_invalid_values_rejected(value):
    with pytest.raises(ValidationError):
        ConfidenceDimension(value=value, method="m", version="1")


@pytest.mark.parametrize(
    "kwargs",
    [
        {"value": 0.5},
        {"value": 0.5, "method": "m"},
        {"value": 0.5, "version": "1"},
        {"value": 0.5, "method": " ", "version": "1"},
        {"value": 0.5, "method": "m", "version": ""},
        {"method": "m"},
        {"version": "1"},
        {"value": None, "method": "m", "version": "1"},
    ],
)
def test_method_and_version_required_for_known_value_only(kwargs):
    with pytest.raises(ValidationError):
        ConfidenceDimension(**kwargs)


def test_profile_rejects_unknown_fields_and_future_version():
    with pytest.raises(ValidationError):
        ObservationConfidenceProfile(overall=known())
    with pytest.raises(ValidationError):
        ObservationConfidenceProfile(schema_version=2)


def test_profile_json_round_trip_preserves_nulls():
    obs = observation(
        confidence=ObservationConfidenceProfile(
            source_reliability=known(0.9),
            identity_match_confidence=ConfidenceDimension(),
        )
    )
    payload = json.loads(json.dumps(obs.model_dump(mode="json")))
    assert payload["confidence"]["schema_version"] == 1
    assert payload["confidence"]["assertion_confidence"] is None
    assert payload["confidence"]["identity_match_confidence"] == {
        "value": None,
        "method": None,
        "version": None,
    }
    restored = IntelligenceObservation.model_validate(payload)
    assert restored == obs
    assert semantic_observation_hash(restored) == semantic_observation_hash(obs)


def test_history_adapter_payload_preserves_profile_and_hash():
    """JSONB payload written by the history adapter round-trips intact."""
    from app.adapters.infrastructure.intelligence.supabase_intelligence_history import (
        SupabaseIntelligenceHistoryAdapter as WorkerHistoryAdapter,
    )

    obs = observation(
        confidence=ObservationConfidenceProfile(
            source_reliability=known(0.9),
            assertion_confidence=ConfidenceDimension(),
        )
    )
    row = WorkerHistoryAdapter._observation_row(obs)
    assert row["content_hash"] == semantic_observation_hash(obs)
    restored = IntelligenceObservation.model_validate(
        json.loads(json.dumps(row["payload"]))
    )
    assert restored == obs
    assert semantic_observation_hash(restored) == row["content_hash"]


def test_history_adapter_legacy_payload_keeps_legacy_hash():
    from app.adapters.infrastructure.intelligence.supabase_intelligence_history import (
        SupabaseIntelligenceHistoryAdapter as WorkerHistoryAdapter,
    )

    row = WorkerHistoryAdapter._observation_row(observation())
    assert row["content_hash"] == LEGACY_HASH
