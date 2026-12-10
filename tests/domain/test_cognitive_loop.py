"""CognitiveLoop (observe mode) — first slice of the Iron-Man cognitive loop.

Roadmap §13 (Cognitive Runtime) requires the first prototype to run in
shadow/observe mode, with no external actions. Roadmap §15 (vertical slice)
requires: perception emits an observation -> World Model updates -> memory
recalls related occurrences -> an investigation is proposed.

This module is the loop that ties those steps together, proposal-only:
perceive -> project -> recall -> propose. It never executes tools, calls a
network, or mutates production state.
"""

import inspect
from datetime import datetime, timedelta, timezone

import pytest

from app.domain.cognitive.cognitive_loop import (
    CognitiveCycleResult,
    CognitiveLoop,
    InitiativeCandidate,
    InMemoryRecall,
)
from app.domain.intelligence.contracts import (
    IntelligenceEvidence,
    IntelligenceObservation,
)
from app.domain.intelligence.world_model import WorldModelProjector

NOW = datetime(2026, 12, 1, 12, 0, tzinfo=timezone.utc)
LATER = NOW + timedelta(minutes=5)


def observation(
    source_id: str,
    entity_id: str,
    *,
    callsign: str = "SHARED-CALLSIGN",
    entity_type: str = "aircraft",
    observed_at: datetime = NOW,
) -> IntelligenceObservation:
    return IntelligenceObservation(
        observation_id=f"{source_id}:{entity_id}:{observed_at.isoformat()}",
        source_id=source_id,
        entity_type=entity_type,
        entity_id=entity_id,
        observed_at=observed_at,
        attributes={"callsign": callsign},
        evidence=(
            IntelligenceEvidence(
                source_id=source_id,
                source_name=source_id,
                url="https://example.org/source",
                collected_at=observed_at,
                license_or_terms="Test fixture",
            ),
        ),
    )


def projector(*, version: str = "1"):
    return WorldModelProjector(
        projector_id="jarvis.world-model",
        projector_version=version,
    )


def test_first_seen_observation_projects_and_proposes():
    loop = CognitiveLoop(projector())
    result = loop.run_cycle(
        [observation("provider-a", "asset-1")],
        scope_id="scope:user:1",
    )

    assert isinstance(result, CognitiveCycleResult)
    assert len(result.projections) == 1
    assert len(result.candidates) == 1
    candidate = result.candidates[0]
    assert isinstance(candidate, InitiativeCandidate)
    assert candidate.reason == "first_seen"
    assert candidate.scope_id == "scope:user:1"
    assert candidate.entity_id == result.projections[0].entity_id
    assert candidate.projection_idempotency_key == result.projections[0].idempotency_key
    assert candidate.observed_at == NOW
    assert result.skipped_observation_ids == ()
    assert result.errors == ()


def test_replaying_the_same_observation_is_idempotent():
    loop = CognitiveLoop(projector())
    item = observation("provider-a", "asset-1")
    first = loop.run_cycle([item], scope_id="scope:user:1")
    second = loop.run_cycle([item], scope_id="scope:user:1")

    assert len(first.candidates) == 1
    assert len(second.projections) == 0
    assert len(second.candidates) == 0
    assert second.skipped_observation_ids == (item.observation_id,)
    assert second.errors == ()


def test_same_entity_new_state_proposes_state_changed():
    loop = CognitiveLoop(projector())
    loop.run_cycle(
        [observation("provider-a", "asset-1", callsign="ALPHA")],
        scope_id="scope:user:1",
    )
    result = loop.run_cycle(
        [observation("provider-a", "asset-1", callsign="BRAVO", observed_at=LATER)],
        scope_id="scope:user:1",
    )

    assert len(result.projections) == 1
    assert len(result.candidates) == 1
    assert result.candidates[0].reason == "state_changed"
    assert result.candidates[0].observed_at == LATER
    assert result.skipped_observation_ids == ()
    assert result.errors == ()


def test_same_entity_same_state_at_a_later_time_proposes_nothing():
    loop = CognitiveLoop(projector())
    loop.run_cycle(
        [observation("provider-a", "asset-1", callsign="ALPHA")],
        scope_id="scope:user:1",
    )
    result = loop.run_cycle(
        [observation("provider-a", "asset-1", callsign="ALPHA", observed_at=LATER)],
        scope_id="scope:user:1",
    )

    # The projection is still recorded (a new observation happened), but the
    # entity state did not change, so no initiative is proposed.
    assert len(result.projections) == 1
    assert len(result.candidates) == 0
    assert result.skipped_observation_ids == ()
    assert result.errors == ()


def test_recall_seeds_prior_state_from_memory():
    recall = InMemoryRecall()
    first_loop = CognitiveLoop(projector(), recall=recall)
    first_loop.run_cycle(
        [observation("provider-a", "asset-1", callsign="ALPHA")],
        scope_id="scope:user:1",
    )

    # A fresh loop sharing the same recall (e.g. after a restart, if the
    # recall were durable) must not re-propose "first_seen" for the same
    # state, and must detect a real change.
    second_loop = CognitiveLoop(projector(), recall=recall)
    unchanged = second_loop.run_cycle(
        [observation("provider-a", "asset-1", callsign="ALPHA", observed_at=LATER)],
        scope_id="scope:user:1",
    )
    assert len(unchanged.candidates) == 0

    changed = second_loop.run_cycle(
        [
            observation(
                "provider-a",
                "asset-1",
                callsign="CHARLIE",
                observed_at=LATER + timedelta(minutes=5),
            )
        ],
        scope_id="scope:user:1",
    )
    assert len(changed.candidates) == 1
    assert changed.candidates[0].reason == "state_changed"


def test_candidate_ids_are_stable_and_distinct():
    loop = CognitiveLoop(projector())
    result = loop.run_cycle(
        [
            observation("provider-a", "asset-1", callsign="ALPHA"),
            observation("provider-a", "asset-2", callsign="BRAVO"),
        ],
        scope_id="scope:user:1",
    )

    assert len(result.candidates) == 2
    ids = [candidate.candidate_id for candidate in result.candidates]
    assert len(set(ids)) == 2
    assert all(candidate_id.startswith("candidate:") for candidate_id in ids)

    # Re-running the same cycle in a fresh loop with the same recall gives
    # the same candidate ids for the same state.
    recall = InMemoryRecall()
    loop_a = CognitiveLoop(projector(), recall=recall)
    result_a = loop_a.run_cycle(
        [observation("provider-a", "asset-1", callsign="ALPHA")],
        scope_id="scope:user:1",
    )
    assert result_a.candidates[0].candidate_id == result.candidates[0].candidate_id


def test_only_observe_mode_exists():
    with pytest.raises(ValueError, match="observe"):
        CognitiveLoop(projector(), mode="execute")
    with pytest.raises(ValueError, match="observe"):
        CognitiveLoop(projector(), mode="act")


def test_blank_scope_is_rejected_fail_fast():
    loop = CognitiveLoop(projector())
    with pytest.raises(ValueError, match="scope_id"):
        loop.run_cycle([observation("provider-a", "asset-1")], scope_id="  ")


def test_one_bad_observation_does_not_abort_the_cycle():
    loop = CognitiveLoop(projector())
    good = observation("provider-a", "asset-1")
    # A naive (timezone-unaware) observed_at passes the Pydantic model but
    # the projector rejects it. The cycle must record the error and still
    # process the good observation.
    naive = observation(
        "provider-a",
        "asset-2",
        observed_at=datetime(2026, 12, 1, 12, 0),
    )
    result = loop.run_cycle([naive, good], scope_id="scope:user:1")

    assert len(result.projections) == 1
    assert len(result.candidates) == 1
    assert result.candidates[0].entity_id == result.projections[0].entity_id
    assert len(result.errors) == 1
    assert naive.observation_id in result.errors[0]
    assert result.skipped_observation_ids == ()


def test_cycle_level_scope_error_fails_fast():
    loop = CognitiveLoop(projector())
    with pytest.raises(ValueError):
        loop.run_cycle(
            [observation("provider-a", "asset-1")],
            scope_id="x" * 201,
        )


def test_observe_mode_has_no_executor_or_dispatcher():
    # The loop must not accept any tool, dispatcher, executor or network
    # dependency: observe mode is proposal-only by construction.
    params = inspect.signature(CognitiveLoop.__init__).parameters
    assert set(params) == {"self", "projector", "mode", "recall"}
    assert "dispatcher" not in params
    assert "executor" not in params
    assert "tool" not in str(params)
    run_params = inspect.signature(CognitiveLoop.run_cycle).parameters
    assert set(run_params) == {"self", "observations", "scope_id"}
