"""Convert public USGS/EONET events into World Model observations (Gate 2b).

The World Model ingestion service only accepts ``IntelligenceObservation``
records, while the direct USGS and NASA EONET feeds (and their OSIRIS
aggregations) arrive as ``IntelligenceEvent`` records. Allowlisting those
source_ids without this conversion therefore quarantines everything: no
observation ever carries them. This module is the pure, I/O-free bridge.

Design rules (see ``docs/WORLD_MODEL_SOURCE_AUDIT_GATE2B.md``):

- Only ``usgs_earthquakes`` and ``nasa_eonet`` convert. Every other event
  source (GDELT, OSIRIS news/fires/weather, ...) returns ``None`` so the
  existing fail-closed ``SourceScopePolicy`` remains the only authority on
  what may project; conversion never grants scope.
- ``entity_type`` is fixed per source (``earthquake`` / ``natural_event``)
  because it is part of the provider identity namespace: a category rename
  upstream must not split one entity into two. The category is preserved
  as an attribute instead.
- ``entity_id`` is the event_id, which both the public adapter and the
  OSIRIS adapter already derive canonically from the provider id, so the
  same upstream event keeps one provider identity across both routes.
- ``observed_at`` is the event time (``occurred_at``, else
  ``published_at``), never the collection instant. Re-collecting an
  unchanged event therefore replays as an idempotent duplicate instead of
  minting a new snapshot every worker cycle. Events with no event time
  are not converted (fail-closed): they remain in event history, but a
  collection-time stamp would grow the World Model without bound.
- ``observation_id`` is content-addressed over the converted payload
  (evidence ``collected_at`` excluded, matching the semantic hash). An
  upstream revision (e.g. a corrected magnitude at the same event time)
  or the public-vs-OSIRIS evidence variant becomes a new snapshot claim
  for the same entity instead of an idempotency conflict that would
  silently drop whichever variant arrived second.
- Evidence is carried verbatim: provenance, publisher and
  ``license_or_terms`` are never rewritten by conversion. An event whose
  evidence source_id disagrees with its own source_id is rejected.
- The producer confidence policy (``confidence_policy``) declares the
  ADR-007 profile at conversion: source_reliability 0.95
  (``official-public-feed`` v1) and observation_confidence from record
  completeness; identity/assertion stay null. The profile is part of
  the content-addressed observation_id, so a policy-version change is
  a new snapshot claim, never an idempotency conflict.
"""

from __future__ import annotations

import hashlib
import json
from collections.abc import Iterable
from datetime import datetime, timezone
from math import isfinite
from typing import Any

from app.domain.intelligence.confidence_policy import (
    producer_confidence_profile,
)
from app.domain.intelligence.contracts import (
    IntelligenceEvent,
    IntelligenceObservation,
    ObservationConfidenceProfile,
)

# Fixed entity_type per convertible source_id. Adding a source here is a
# policy decision (license/scope audit first), not a convenience change.
EVENT_OBSERVATION_ENTITY_TYPES: dict[str, str] = {
    "usgs_earthquakes": "earthquake",
    "nasa_eonet": "natural_event",
}

_MAX_ATTRIBUTE_STRING = 1000


def _as_utc(value: datetime) -> datetime:
    """Normalize to UTC; naive stamps are UTC by collector convention."""
    if value.tzinfo is None or value.utcoffset() is None:
        return value.replace(tzinfo=timezone.utc)
    return value.astimezone(timezone.utc)


def _attributes(event: IntelligenceEvent) -> dict[str, Any]:
    attributes: dict[str, Any] = {
        "event_id": event.event_id,
        "domain": event.domain,
        "category": event.category,
        "title": event.title[:_MAX_ATTRIBUTE_STRING],
        "url": str(event.url)[:_MAX_ATTRIBUTE_STRING],
        "converted_from": "intelligence_event",
    }
    if event.summary:
        # Lossy by contract (attribute strings cap at 1000 chars); the
        # full summary remains in the event-history snapshot.
        attributes["summary"] = event.summary[:_MAX_ATTRIBUTE_STRING]
    if event.magnitude is not None and isfinite(event.magnitude):
        attributes["magnitude"] = event.magnitude
        if event.magnitude_unit:
            attributes["magnitude_unit"] = event.magnitude_unit
    return attributes


def _observation_id(
    *,
    source_id: str,
    entity_type: str,
    entity_id: str,
    observed_at: datetime,
    event: IntelligenceEvent,
    attributes: dict[str, Any],
    confidence: ObservationConfidenceProfile | None,
) -> str:
    evidence = event.evidence.model_dump(mode="json")
    evidence.pop("collected_at", None)
    canonical = json.dumps(
        {
            "source_id": source_id,
            "entity_type": entity_type,
            "entity_id": entity_id,
            "observed_at": observed_at.isoformat(),
            "position": (
                event.location.model_dump(mode="json")
                if event.location is not None
                else None
            ),
            "attributes": attributes,
            "evidence": evidence,
            "confidence": (
                confidence.model_dump(mode="json")
                if confidence is not None
                else None
            ),
        },
        ensure_ascii=False,
        sort_keys=True,
        separators=(",", ":"),
        allow_nan=False,
    )
    digest = hashlib.sha256(canonical.encode("utf-8")).hexdigest()[:32]
    return f"{source_id}:{entity_type}:{digest}"


def convert_event_to_observation(
    event: Any,
) -> IntelligenceObservation | None:
    """Convert one USGS/EONET event, or return None when not convertible.

    Never raises for foreign or malformed input: the worker feeds it the
    whole report, and a non-convertible event is a normal outcome, not a
    cycle failure. Scope authorization stays with SourceScopePolicy.
    """
    if not isinstance(event, IntelligenceEvent):
        return None
    entity_type = EVENT_OBSERVATION_ENTITY_TYPES.get(event.source_id)
    if entity_type is None:
        return None
    if event.evidence.source_id != event.source_id:
        return None
    event_time = event.occurred_at or event.published_at
    if event_time is None:
        return None
    observed_at = _as_utc(event_time)
    attributes = _attributes(event)
    confidence = producer_confidence_profile(event)
    return IntelligenceObservation(
        observation_id=_observation_id(
            source_id=event.source_id,
            entity_type=entity_type,
            entity_id=event.event_id,
            observed_at=observed_at,
            event=event,
            attributes=attributes,
            confidence=confidence,
        ),
        source_id=event.source_id,
        entity_type=entity_type,
        entity_id=event.event_id,
        observed_at=observed_at,
        position=event.location,
        attributes=attributes,
        evidence=(event.evidence,),
        confidence=confidence,
    )


def convert_events_to_observations(
    events: Iterable[Any],
) -> tuple[IntelligenceObservation, ...]:
    """Convert a batch, dropping non-convertible and exact replays.

    Order is the input order. Two identical events (same content-addressed
    observation_id) collapse to one; revisions and evidence variants of
    the same entity are kept as distinct snapshots.
    """
    converted: list[IntelligenceObservation] = []
    seen: set[str] = set()
    for event in events or ():
        observation = convert_event_to_observation(event)
        if observation is None or observation.observation_id in seen:
            continue
        seen.add(observation.observation_id)
        converted.append(observation)
    return tuple(converted)


__all__ = [
    "EVENT_OBSERVATION_ENTITY_TYPES",
    "convert_event_to_observation",
    "convert_events_to_observations",
]
