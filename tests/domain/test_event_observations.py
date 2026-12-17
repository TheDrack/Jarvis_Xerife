"""Gate 2b event-to-observation converter tests (pure, no network).

Covers the contract that makes the old USGS/EONET allowlist work: events
become observations with stable provider identity, event-time stamps
(replay = duplicate, not hourly churn), content-addressed observation
ids (revisions/variants are new snapshots, never idempotency conflicts)
and verbatim evidence. Non-audited sources never convert.
"""

from __future__ import annotations

from datetime import datetime, timedelta, timezone

from app.domain.intelligence.contracts import (
    GeoPoint,
    IntelligenceEvent,
    IntelligenceEvidence,
)
from app.domain.intelligence.event_observations import (
    convert_event_to_observation,
    convert_events_to_observations,
)
from app.domain.intelligence.world_model_repository import (
    canonical_observation_hash,
    source_event_idempotency_key,
)
from app.domain.intelligence.source_scope_policy import (
    ScopeClass,
    ScopeReference,
)

OCCURRED = datetime(2026, 12, 16, 10, 0, tzinfo=timezone.utc)
COLLECTED = datetime(2026, 12, 16, 14, 0, tzinfo=timezone.utc)


def usgs_event(**overrides):
    fields = {
        "event_id": "usgs_earthquakes:abc123",
        "source_id": "usgs_earthquakes",
        "domain": "climate_disaster",
        "category": "earthquake",
        "title": "M 5.1 - 10km S of Example",
        "url": "https://earthquake.usgs.gov/earthquakes/eventpage/abc123",
        "occurred_at": OCCURRED,
        "observed_at": COLLECTED,
        "location": GeoPoint(latitude=-27.6, longitude=-48.5),
        "magnitude": 5.1,
        "magnitude_unit": "magnitude",
        "evidence": IntelligenceEvidence(
            source_id="usgs_earthquakes",
            source_name="USGS Earthquake Hazards Program",
            url="https://earthquake.usgs.gov/earthquakes/eventpage/abc123",
            collected_at=COLLECTED,
            license_or_terms=(
                "USGS public earthquake feed; retain attribution "
                "and source URL"
            ),
        ),
    }
    fields.update(overrides)
    return IntelligenceEvent(**fields)


def eonet_event(**overrides):
    fields = {
        "event_id": "nasa_eonet:def456",
        "source_id": "nasa_eonet",
        "domain": "climate_disaster",
        "category": "Wildfires",
        "title": "Example Fire",
        "summary": "Open natural event.",
        "url": "https://eonet.gsfc.nasa.gov/api/v3/events/EONET_1",
        "occurred_at": OCCURRED,
        "observed_at": COLLECTED,
        "location": GeoPoint(latitude=10.0, longitude=20.0),
        "evidence": IntelligenceEvidence(
            source_id="nasa_eonet",
            source_name="NASA EONET",
            url="https://eonet.gsfc.nasa.gov/api/v3/events/EONET_1",
            collected_at=COLLECTED,
            license_or_terms=(
                "NASA EONET API metadata; verify linked source terms "
                "before redistribution"
            ),
        ),
    }
    fields.update(overrides)
    return IntelligenceEvent(**fields)


def test_usgs_event_converts_with_stable_identity_and_event_time():
    observation = convert_event_to_observation(usgs_event())
    assert observation is not None
    assert observation.source_id == "usgs_earthquakes"
    assert observation.entity_type == "earthquake"
    assert observation.entity_id == "usgs_earthquakes:abc123"
    # Event time, not collection time: replays stay duplicates.
    assert observation.observed_at == OCCURRED
    assert observation.position == GeoPoint(latitude=-27.6, longitude=-48.5)
    assert observation.attributes["magnitude"] == 5.1
    assert observation.attributes["category"] == "earthquake"
    assert observation.attributes["converted_from"] == "intelligence_event"
    # Evidence is verbatim, license included.
    assert observation.evidence[0].source_name.startswith("USGS")
    assert "retain attribution" in observation.evidence[0].license_or_terms


def test_eonet_entity_type_is_fixed_category_is_attribute():
    observation = convert_event_to_observation(eonet_event())
    assert observation is not None
    assert observation.entity_type == "natural_event"
    assert observation.attributes["category"] == "Wildfires"
    assert observation.attributes["summary"] == "Open natural event."


def test_replay_same_event_is_identical_observation():
    first = convert_event_to_observation(usgs_event())
    # Later collection instant + later evidence collected_at: the same
    # upstream event must not mint a new snapshot.
    later = COLLECTED + timedelta(hours=1)
    replay = convert_event_to_observation(
        usgs_event(
            observed_at=later,
            evidence=usgs_event().evidence.model_copy(
                update={"collected_at": later}
            ),
        )
    )
    assert first is not None and replay is not None
    assert replay.observation_id == first.observation_id
    assert canonical_observation_hash(replay) == canonical_observation_hash(
        first
    )
    scope = ScopeReference(scope_class=ScopeClass.GLOBAL, scope_id="global")
    assert source_event_idempotency_key(
        scope, replay
    ) == source_event_idempotency_key(scope, first)


def test_revision_same_event_time_is_new_snapshot_same_entity():
    first = convert_event_to_observation(usgs_event())
    revised = convert_event_to_observation(
        usgs_event(magnitude=5.4, title="M 5.4 - 10km S of Example")
    )
    assert first is not None and revised is not None
    assert revised.entity_id == first.entity_id
    assert revised.entity_type == first.entity_type
    assert revised.observed_at == first.observed_at
    # Content-addressed id: new claim, not an idempotency conflict.
    assert revised.observation_id != first.observation_id
    scope = ScopeReference(scope_class=ScopeClass.GLOBAL, scope_id="global")
    assert source_event_idempotency_key(
        scope, revised
    ) != source_event_idempotency_key(scope, first)


def test_osiris_evidence_variant_is_new_snapshot_same_entity():
    direct = convert_event_to_observation(usgs_event())
    via_osiris = convert_event_to_observation(
        usgs_event(
            summary="depth_km=12; tsunami=False",
            evidence=IntelligenceEvidence(
                source_id="usgs_earthquakes",
                source_name="USGS Earthquake Hazards Program (via OSIRIS)",
                url="https://earthquake.usgs.gov/earthquakes/eventpage/abc123",
                publisher="USGS",
                published_at=OCCURRED,
                collected_at=COLLECTED,
                license_or_terms=(
                    "OSIRIS aggregation of USGS earthquake GeoJSON; "
                    "preserve USGS event-page attribution and original "
                    "USGS data terms."
                ),
            ),
        )
    )
    assert direct is not None and via_osiris is not None
    assert via_osiris.entity_id == direct.entity_id
    assert via_osiris.observation_id != direct.observation_id
    assert "via OSIRIS" in via_osiris.evidence[0].source_name


def test_non_audited_sources_never_convert():
    for source_id in ("gdelt", "osiris_news", "osiris_maritime", "osiris_cctv"):
        event = usgs_event(
            event_id=f"{source_id}:x1",
            source_id=source_id,
            evidence=IntelligenceEvidence(
                source_id=source_id,
                source_name=source_id,
                url="https://example.org/item",
                collected_at=COLLECTED,
                license_or_terms="terms",
            ),
        )
        assert convert_event_to_observation(event) is None


def test_event_without_event_time_does_not_convert():
    # Only a collection instant: converting would churn hourly.
    assert (
        convert_event_to_observation(
            usgs_event(occurred_at=None, published_at=None)
        )
        is None
    )
    published_only = convert_event_to_observation(
        usgs_event(occurred_at=None, published_at=OCCURRED)
    )
    assert published_only is not None
    assert published_only.observed_at == OCCURRED


def test_evidence_source_mismatch_and_foreign_input_rejected():
    mismatched = usgs_event(
        evidence=IntelligenceEvidence(
            source_id="nasa_eonet",
            source_name="NASA EONET",
            url="https://example.org/item",
            collected_at=COLLECTED,
            license_or_terms="terms",
        )
    )
    assert convert_event_to_observation(mismatched) is None
    assert convert_event_to_observation(None) is None
    assert convert_event_to_observation({"source_id": "usgs_earthquakes"}) is None
    assert convert_events_to_observations(None) == ()


def test_naive_event_time_is_treated_as_utc():
    observation = convert_event_to_observation(
        usgs_event(occurred_at=datetime(2026, 12, 16, 10, 0))
    )
    assert observation is not None
    assert observation.observed_at == OCCURRED


def test_non_finite_magnitude_is_omitted_not_fatal():
    observation = convert_event_to_observation(
        usgs_event(magnitude=float("inf"))
    )
    assert observation is not None
    assert "magnitude" not in observation.attributes


def test_long_summary_truncates_to_attribute_contract():
    observation = convert_event_to_observation(
        eonet_event(summary="x" * 4000)
    )
    assert observation is not None
    assert len(observation.attributes["summary"]) == 1000


def test_batch_dedupes_exact_replays_keeps_revisions():
    batch = convert_events_to_observations(
        [
            usgs_event(),
            usgs_event(),
            usgs_event(magnitude=5.4),
            eonet_event(),
            usgs_event(
                event_id="gdelt:x1",
                source_id="gdelt",
                evidence=IntelligenceEvidence(
                    source_id="gdelt",
                    source_name="GDELT",
                    url="https://example.org/news",
                    collected_at=COLLECTED,
                    license_or_terms="terms",
                ),
            ),
        ]
    )
    assert [item.source_id for item in batch] == [
        "usgs_earthquakes",
        "usgs_earthquakes",
        "nasa_eonet",
    ]
