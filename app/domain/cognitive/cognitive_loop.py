"""CognitiveLoop — one observe-mode cycle of the Jarvis cognitive loop.

Roadmap ``docs/COGNITIVE_ROADMAP.md`` §13 (Cognitive Runtime) requires the
first prototype to run in shadow/observe mode, with no external actions.
Roadmap §15 (vertical slice) requires: perception emits an observation ->
World Model updates -> memory recalls related occurrences -> an
investigation is proposed.

This loop ties those steps together, proposal-only:

    perceive -> project -> recall -> propose

It never executes tools, calls a network, or mutates production state.
The only mode that exists is ``"observe"``; any other mode is rejected at
construction (fail-closed). The loop holds no tool, dispatcher, executor or
network dependency, so observe mode is proposal-only by construction.

Change detection uses a *state* hash (source, entity, attributes, position)
that excludes ``observed_at`` and evidence. The canonical semantic snapshot
hash (ADR-004) preserves ``observed_at``, so it changes on every new
observation even when nothing moved; it is the right key for the snapshot
reference, but the wrong key for "did the entity change?".
"""

from __future__ import annotations

import hashlib
import json
from collections import OrderedDict
from datetime import datetime
from typing import Iterable, Literal, Protocol

from pydantic import BaseModel, ConfigDict, Field

from app.domain.intelligence.contracts import (
    IntelligenceObservation,
    semantic_observation_hash,
)
from app.domain.intelligence.world_model import (
    WorldModelProjection,
    WorldModelProjector,
)

_SHA256 = r"^[0-9a-f]{64}$"


def _digest(*parts: str) -> str:
    """SHA-256 over the canonical JSON of the parts (no delimiter joining)."""
    encoded = json.dumps(
        list(parts),
        ensure_ascii=False,
        sort_keys=False,
        separators=(",", ":"),
        allow_nan=False,
    ).encode("utf-8")
    return hashlib.sha256(encoded).hexdigest()


def _state_hash(observation: IntelligenceObservation) -> str:
    """Hash of the observation's stable state (excludes observed_at/evidence).

    Two observations of the same entity with the same attributes and
    position have the same state hash even at different times; a change in
    attributes or position changes it.
    """
    state = {
        "source_id": observation.source_id,
        "entity_type": observation.entity_type,
        "entity_id": observation.entity_id,
        "attributes": observation.attributes,
        "position": (
            observation.position.model_dump(mode="json")
            if observation.position is not None
            else None
        ),
    }
    encoded = json.dumps(
        state,
        ensure_ascii=False,
        sort_keys=True,
        separators=(",", ":"),
        allow_nan=False,
    ).encode("utf-8")
    return hashlib.sha256(encoded).hexdigest()


class InitiativeCandidate(BaseModel):
    """A proposal-only initiative: data, never an action.

    The candidate id is stable: the same scope/entity/reason/projection
    always yields the same id, so re-running a cycle never duplicates it.
    """

    model_config = ConfigDict(frozen=True, extra="forbid")

    candidate_id: str = Field(pattern=r"^candidate:[0-9a-f]{64}$")
    scope_id: str = Field(min_length=1, max_length=200)
    entity_id: str = Field(min_length=1, max_length=200)
    reason: Literal["first_seen", "state_changed"]
    projection_idempotency_key: str = Field(pattern=_SHA256)
    observed_at: datetime


class CognitiveCycleResult(BaseModel):
    """Everything one observe-mode cycle produced, as data only."""

    model_config = ConfigDict(frozen=True, extra="forbid")

    projections: tuple[WorldModelProjection, ...] = ()
    candidates: tuple[InitiativeCandidate, ...] = ()
    skipped_observation_ids: tuple[str, ...] = ()
    errors: tuple[str, ...] = ()


class MemoryRecall(Protocol):
    """Minimal memory port the loop uses to detect change.

    Only the last stable state hash per entity is needed. A durable
    implementation (backed by the World Model / memory store) can replace
    :class:`InMemoryRecall` without changing the loop.
    """

    def recall_last_state(self, entity_id: str) -> str | None:
        """Return the last state hash recorded for the entity, or None."""
        ...

    def remember(self, entity_id: str, state_hash: str) -> None:
        """Record the current state hash for the entity."""
        ...


class InMemoryRecall:
    """Process-local recall, for tests and for callers without a store.

    State is lost on restart. That is explicit, not hidden: a durable
    recall must be supplied for the loop to survive restarts.

    Bounded: at most ``max_entities`` entities are remembered (default
    100_000); beyond the cap the oldest-inserted entity is evicted FIFO.
    Re-remembering an existing entity updates its hash without changing
    its eviction position.
    """

    def __init__(self, *, max_entities: int = 100_000) -> None:
        if isinstance(max_entities, bool) or not isinstance(max_entities, int):
            raise TypeError("max_entities must be an integer")
        if max_entities < 1:
            raise ValueError("max_entities must be >= 1")
        self._max_entities = max_entities
        self._last_state_by_entity: OrderedDict[str, str] = OrderedDict()

    def recall_last_state(self, entity_id: str) -> str | None:
        return self._last_state_by_entity.get(entity_id)

    def remember(self, entity_id: str, state_hash: str) -> None:
        if entity_id not in self._last_state_by_entity:
            while len(self._last_state_by_entity) >= self._max_entities:
                self._last_state_by_entity.popitem(last=False)
        self._last_state_by_entity[entity_id] = state_hash


class CognitiveLoop:
    """One observe-mode cycle: perceive -> project -> recall -> propose.

    The loop keeps an in-memory set of projection idempotency keys so an
    exact replay of an observation is skipped (idempotent), and it consults
    the recall port to decide whether an entity was first seen, changed
    state, or is unchanged.

    The seen-key set is bounded (``max_seen_keys``, default 100_000) with
    FIFO eviction: an evicted key replayed later is processed again,
    which is safe because projection and candidate ids are deterministic
    and recall still suppresses duplicate candidates for unchanged state.
    """

    def __init__(
        self,
        projector: WorldModelProjector,
        *,
        mode: str = "observe",
        recall: MemoryRecall | None = None,
        max_seen_keys: int = 100_000,
    ) -> None:
        if mode != "observe":
            raise ValueError(
                "cognitive loop only supports observe mode "
                f"(got {mode!r}); no execution mode exists yet"
            )
        if not isinstance(projector, WorldModelProjector):
            raise TypeError("projector must be a WorldModelProjector")
        if isinstance(max_seen_keys, bool) or not isinstance(max_seen_keys, int):
            raise TypeError("max_seen_keys must be an integer")
        if max_seen_keys < 1:
            raise ValueError("max_seen_keys must be >= 1")
        self._projector = projector
        self._recall = recall if recall is not None else InMemoryRecall()
        self._max_seen_keys = max_seen_keys
        self._seen_idempotency_keys: OrderedDict[str, None] = OrderedDict()
        # Same FIFO bound as the seen-key set.
        self._last_observed_at_by_entity: OrderedDict[str, datetime] = (
            OrderedDict()
        )

    def run_cycle(
        self,
        observations: Iterable[IntelligenceObservation],
        *,
        scope_id: str,
    ) -> CognitiveCycleResult:
        normalized_scope = scope_id.strip()
        if not normalized_scope:
            raise ValueError("scope_id must not be blank")
        if len(normalized_scope) > 200:
            raise ValueError("scope_id must be <= 200 characters")

        projections: list[WorldModelProjection] = []
        candidates: list[InitiativeCandidate] = []
        skipped: list[str] = []
        errors: list[str] = []

        for observation in observations:
            try:
                snapshot_hash = semantic_observation_hash(observation)
                projection = self._projector.project(
                    observation,
                    scope_id=normalized_scope,
                    snapshot_content_hash=snapshot_hash,
                )
                if projection.idempotency_key in self._seen_idempotency_keys:
                    skipped.append(observation.observation_id)
                    continue

                # Monotonic guard: an observation older than the newest
                # one already processed for this entity still projects
                # (it is valid evidence), but it must not overwrite the
                # remembered state or raise a spurious state_changed.
                last_observed = self._last_observed_at_by_entity.get(
                    projection.entity_id
                )
                stale = (
                    last_observed is not None
                    and projection.observed_at < last_observed
                )

                candidate: InitiativeCandidate | None = None
                if not stale:
                    state_hash = _state_hash(observation)
                    prior = self._recall.recall_last_state(projection.entity_id)
                    if prior is None:
                        reason: Literal["first_seen", "state_changed"] | None = (
                            "first_seen"
                        )
                    elif prior != state_hash:
                        reason = "state_changed"
                    else:
                        reason = None
                    if reason is not None:
                        candidate = InitiativeCandidate(
                            candidate_id="candidate:"
                            + _digest(
                                normalized_scope,
                                projection.entity_id,
                                reason,
                                projection.idempotency_key,
                            ),
                            scope_id=normalized_scope,
                            entity_id=projection.entity_id,
                            reason=reason,
                            projection_idempotency_key=(
                                projection.idempotency_key
                            ),
                            observed_at=projection.observed_at,
                        )
                    self._recall.remember(projection.entity_id, state_hash)
            except Exception as exc:  # per-observation failure: record, continue
                # Nothing is marked seen and no projection is emitted, so
                # a retry of the same observation reprocesses it fully
                # instead of losing the projection to a recall failure.
                errors.append(f"{observation.observation_id}: {exc}")
                continue

            # Only a fully processed observation is marked seen/emitted.
            while len(self._seen_idempotency_keys) >= self._max_seen_keys:
                self._seen_idempotency_keys.popitem(last=False)
            self._seen_idempotency_keys[projection.idempotency_key] = None
            projections.append(projection)
            if not stale:
                if (
                    projection.entity_id
                    not in self._last_observed_at_by_entity
                ):
                    while (
                        len(self._last_observed_at_by_entity)
                        >= self._max_seen_keys
                    ):
                        self._last_observed_at_by_entity.popitem(last=False)
                self._last_observed_at_by_entity[projection.entity_id] = (
                    projection.observed_at
                )
            if candidate is not None:
                candidates.append(candidate)

        return CognitiveCycleResult(
            projections=tuple(projections),
            candidates=tuple(candidates),
            skipped_observation_ids=tuple(skipped),
            errors=tuple(errors),
        )
