"""Application port for durable, append-only intelligence history."""

from __future__ import annotations

from typing import Protocol

from app.domain.intelligence.contracts import (
    IntelligenceObservation,
    IntelligenceReport,
    SourceObservationReference,
)


class IntelligenceHistoryRepository(Protocol):
    """Persist normalized intelligence events and observations."""

    def persist(self, report: IntelligenceReport) -> None:
        """Append a report idempotently; never update or delete prior snapshots."""

    def get_observation(
        self, reference: SourceObservationReference
    ) -> IntelligenceObservation | None:
        """Return the exact observation snapshot for a natural-key reference.

        The reference is the ADR-004 unique key (source_id, entity_type,
        entity_id, observed_at, content_hash). Returns None when no row
        matches. Raises when a matching row is incompatible with the
        reference (corrupt payload or hash mismatch): a reference must never
        silently resolve to different evidence.
        """
