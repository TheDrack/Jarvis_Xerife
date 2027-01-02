"""World Model ingestion: classify, project and persist observations (C1).

This service closes the operational World Model cycle inside the
recurring intelligence worker: every collected observation is classified
by the server-side SourceScopePolicy (quarantine by default), authorized
observations are projected through the canonical WorldModelProjector
identity derivation and persisted through the WorldModelRepository port,
whose atomic claim makes replays idempotent (duplicate) instead of
double-writing.

Scope and ownership never come from the observation payload: the policy
decides the scope from the source classification alone, and the
projector receives the scope_id from that decision. A failure on one
observation is counted and isolated; it never aborts the batch.
"""

from __future__ import annotations

import logging
from collections.abc import Iterable
from datetime import datetime
from typing import Any

from app.application.ports.world_model_repository import WorldModelRepository
from app.domain.intelligence.contracts import IntelligenceObservation
from app.domain.intelligence.source_scope_policy import (
    ScopeDecisionStatus,
    SourceScopePolicy,
)
from app.domain.intelligence.world_model import WorldModelProjector
from app.domain.intelligence.world_model_repository import (
    WorldModelPersistStatus,
    WorldModelWrite,
    canonical_observation_hash,
)

logger = logging.getLogger(__name__)


class WorldModelIngestionService:
    """Project authorized observations into the World Model, one by one."""

    def __init__(
        self,
        *,
        repository: WorldModelRepository,
        projector: WorldModelProjector,
        policy: SourceScopePolicy,
    ) -> None:
        if repository is None or projector is None or policy is None:
            raise ValueError("repository, projector and policy are required")
        self._repository = repository
        self._projector = projector
        self._policy = policy

    def rebuild(
        self,
        observations: Iterable[IntelligenceObservation],
        *,
        now: datetime,
    ) -> dict[str, Any]:
        """Replay ADR-004 evidence to rebuild projections (ADR-007 §5.10).

        Deterministic order -- observed_at, then source and observation
        ids -- so the same evidence set rebuilds the same projections
        regardless of input order. Replay is idempotent: evidence that
        is still projected returns duplicate and moves no pointer;
        evidence whose projection was dropped is re-inserted with the
        same deterministic entity/identity/record ids. This never
        deletes anything; dropping projections before a rebuild is an
        operator act outside this service, and running a rebuild
        against production is a gated decision, not a side effect here.
        """
        ordered = sorted(
            observations,
            key=lambda obs: (
                obs.observed_at,
                obs.source_id,
                obs.observation_id,
            ),
        )
        return self.ingest(ordered, now=now)

    def ingest(
        self,
        observations: Iterable[IntelligenceObservation],
        *,
        now: datetime,
    ) -> dict[str, Any]:
        """Ingest a batch; returns plain counters, never raises per item."""
        metrics: dict[str, Any] = {
            "observations": 0,
            "quarantined": 0,
            "failed": 0,
            **{status.value: 0 for status in WorldModelPersistStatus},
        }
        for observation in observations:
            metrics["observations"] += 1
            try:
                decision = self._policy.classify(
                    observation.source_id, now=now
                )
                if (
                    decision.status is not ScopeDecisionStatus.AUTHORIZED
                    or not decision.projection_allowed
                    or decision.scope is None
                ):
                    metrics["quarantined"] += 1
                    continue
                projection = self._projector.project(
                    observation,
                    scope_id=decision.scope.scope_id,
                    snapshot_content_hash=canonical_observation_hash(
                        observation
                    ),
                )
                result = self._repository.persist(
                    WorldModelWrite(
                        source_snapshot=observation,
                        projection=projection,
                        scope_decision=decision,
                    )
                )
                metrics[result.status.value] += 1
            except Exception as exc:  # isolate one observation from the batch
                metrics["failed"] += 1
                logger.warning(
                    "World Model ingestion failed for one observation (%s)",
                    type(exc).__name__,
                )
        return metrics
