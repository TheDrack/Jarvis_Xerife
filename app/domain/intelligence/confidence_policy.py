"""Producer confidence policy for official public feeds (ADR-007 §2.3).

Approved policy (2026-12-26) for the two public sources the World Model
projects, ``usgs_earthquakes`` and ``nasa_eonet``:

- ``source_reliability`` is a declared policy value, not a measurement:
  0.95, method ``official-public-feed``, version ``1``. Both feeds are
  official public feeds from the responsible agency; the value is
  versioned so a future recalibration is a new policy version, never a
  silent rewrite of stored profiles.
- ``observation_confidence`` is record completeness: the weighted
  fraction of relevant fields present, method
  ``weighted-record-completeness``, version ``1``. The essential block
  (provider identity, title, source URL, category and event time --
  all guaranteed by the event contract and the conversion gate)
  weighs 0.50. The remaining 0.50 is split over the optional relevant
  fields per source, so a complete record scores exactly 1.0 and each
  missing optional field lowers the score by exactly its weight:

  - USGS: location 0.25, magnitude 0.20, magnitude unit 0.05 (the
    unit only counts when a magnitude is present; a unit alone
    describes nothing).
  - NASA EONET: location 0.30, summary 0.20.

- ``identity_match_confidence`` and ``assertion_confidence`` stay
  ``null``: no identity resolution or temporal assertion has been
  scored yet, and unknown must never be invented as a number
  (ADR-007 §2.3/§11.4).

The function is pure and deterministic: the same event always yields
the same profile, so ingestion replay stays idempotent. The profile
is part of the observation's semantic content (it enters
``semantic_observation_hash`` and the content-addressed
``observation_id``), so a future policy version produces a new
snapshot claim instead of an idempotency conflict against the old
one. Stored legacy observations without a profile are not backfilled;
their confidence remains unknown (``null``).
"""

from __future__ import annotations

from math import isfinite

from app.domain.intelligence.contracts import (
    ConfidenceDimension,
    IntelligenceEvent,
    ObservationConfidenceProfile,
)

SOURCE_RELIABILITY_VALUE = 0.95
SOURCE_RELIABILITY_METHOD = "official-public-feed"
SOURCE_RELIABILITY_VERSION = "1"

OBSERVATION_CONFIDENCE_METHOD = "weighted-record-completeness"
OBSERVATION_CONFIDENCE_VERSION = "1"

# Essential fields guaranteed present by the event contract/conversion
# gate (identity, title, URL, category, event time).
_ESSENTIAL_WEIGHT = 0.50

# Optional relevant fields per source and their weights. Each source's
# optional weights sum to 0.50, so essential + optional = 1.0.
_OPTIONAL_WEIGHTS: dict[str, dict[str, float]] = {
    "usgs_earthquakes": {
        "location": 0.25,
        "magnitude": 0.20,
        "magnitude_unit": 0.05,
    },
    "nasa_eonet": {
        "location": 0.30,
        "summary": 0.20,
    },
}

POLICY_SOURCE_IDS = frozenset(_OPTIONAL_WEIGHTS)


def _optional_field_present(event: IntelligenceEvent, field: str) -> bool:
    if field == "location":
        return event.location is not None
    if field == "magnitude":
        return event.magnitude is not None and isfinite(event.magnitude)
    if field == "magnitude_unit":
        # A unit without a magnitude describes nothing.
        return bool(event.magnitude_unit) and _optional_field_present(
            event, "magnitude"
        )
    if field == "summary":
        return bool(event.summary and event.summary.strip())
    raise KeyError(f"unknown completeness field: {field}")


def observation_completeness(event: IntelligenceEvent) -> float:
    """Weighted fraction of relevant fields present, in [0.5, 1.0].

    Only defined for the policy sources; other sources have no
    declared completeness policy and must not invent a score.
    """
    weights = _OPTIONAL_WEIGHTS.get(event.source_id)
    if weights is None:
        raise ValueError(
            f"no confidence policy for source_id {event.source_id!r}"
        )
    score = _ESSENTIAL_WEIGHT + sum(
        weight
        for field, weight in weights.items()
        if _optional_field_present(event, field)
    )
    # Round away float representation noise so stored values are
    # clean decimals (0.75, not 0.7499999999999999).
    return round(score, 6)


def producer_confidence_profile(
    event: IntelligenceEvent,
) -> ObservationConfidenceProfile | None:
    """Declared ADR-007 profile for one USGS/EONET event, else None.

    Returning ``None`` for sources outside the policy keeps their
    confidence unknown instead of fabricating a score.
    """
    if event.source_id not in POLICY_SOURCE_IDS:
        return None
    return ObservationConfidenceProfile(
        source_reliability=ConfidenceDimension(
            value=SOURCE_RELIABILITY_VALUE,
            method=SOURCE_RELIABILITY_METHOD,
            version=SOURCE_RELIABILITY_VERSION,
        ),
        observation_confidence=ConfidenceDimension(
            value=observation_completeness(event),
            method=OBSERVATION_CONFIDENCE_METHOD,
            version=OBSERVATION_CONFIDENCE_VERSION,
        ),
        identity_match_confidence=None,
        assertion_confidence=None,
    )


__all__ = [
    "OBSERVATION_CONFIDENCE_METHOD",
    "OBSERVATION_CONFIDENCE_VERSION",
    "POLICY_SOURCE_IDS",
    "SOURCE_RELIABILITY_METHOD",
    "SOURCE_RELIABILITY_VALUE",
    "SOURCE_RELIABILITY_VERSION",
    "observation_completeness",
    "producer_confidence_profile",
]
