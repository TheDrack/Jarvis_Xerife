"""End-to-end tests for the external discovery loop with a fake source."""
from datetime import datetime, timedelta, timezone

import pytest

from app.application.services.external_discovery import (
    Candidate,
    empty_state,
    evaluate,
    parse_state_from_issue_body,
    render_issue_body,
    rotating_queries,
    run_cycle,
)

NOW = datetime(2026, 12, 14, tzinfo=timezone.utc)


def _candidate(name, **overrides):
    base = dict(
        full_name=name,
        html_url=f"https://github.com/{name}",
        description="multi-agent mcp tool harness for autonomous llm agents",
        topics=["ai-agents", "mcp-server"],
        stars=5000,
        forks=400,
        license_id="Apache-2.0",
        pushed_at="2026-12-10T00:00:00Z",
        created_at="2026-03-01T00:00:00Z",
        language="Python",
    )
    base.update(overrides)
    return Candidate(**base)


def test_strong_candidate_is_proposed():
    result = evaluate(_candidate("acme/agent-harness"), now=NOW)
    assert result.decision == "propor"
    assert result.score >= 70
    assert result.red_flags == []


def test_archived_and_unlicensed_candidate_is_ignored_with_flags():
    result = evaluate(
        _candidate("old/dead", archived=True, license_id=None, stars=10,
                   pushed_at="2024-01-01T00:00:00Z"),
        now=NOW,
    )
    assert result.decision == "ignorar"
    assert any("arquivado" in flag for flag in result.red_flags)
    assert any("licença" in flag for flag in result.red_flags)


def test_cycle_discovers_evaluates_registers_and_deduplicates():
    pool = [_candidate(f"org/repo-{i}", stars=1000 * (i + 1)) for i in range(8)]
    fetch = lambda query: pool  # noqa: E731 - fake source, no network

    state, evaluations, summary = run_cycle(empty_state(), fetch, now=NOW)
    assert summary["raw_candidates"] == 8
    assert summary["evaluated_now"] == 5  # per-cycle cap
    assert summary["proposals"] >= 1
    assert state["runs"] == 1
    assert len(state["evaluated"]) == 5
    # Cap keeps the strongest candidates.
    assert "org/repo-7" in state["evaluated"]
    assert "org/repo-0" not in state["evaluated"]

    # Second cycle: already-evaluated repos are skipped, the rest enter.
    state2, evaluations2, summary2 = run_cycle(state, fetch, now=NOW + timedelta(days=1))
    assert summary2["evaluated_now"] == 3
    assert len(state2["evaluated"]) == 8
    assert state2["runs"] == 2

    # Third cycle: nothing fresh, but the loop still records that it ran.
    state3, evaluations3, summary3 = run_cycle(state2, fetch, now=NOW + timedelta(days=2))
    assert evaluations3 == []
    assert summary3["evaluated_now"] == 0
    assert state3["runs"] == 3


def test_material_change_allows_reevaluation():
    fetch = lambda query: [_candidate("org/repo")]  # noqa: E731
    state, _, _ = run_cycle(empty_state(), fetch, now=NOW)
    moved = lambda query: [_candidate("org/repo", pushed_at="2027-02-01T00:00:00Z")]  # noqa: E731
    _, evaluations, summary = run_cycle(state, moved, now=NOW + timedelta(days=50))
    assert summary["evaluated_now"] == 1
    assert evaluations[0].candidate.full_name == "org/repo"


def test_zero_candidates_fails_loudly():
    with pytest.raises(RuntimeError):
        run_cycle(empty_state(), lambda query: [], now=NOW)


def test_stale_previous_cycle_is_flagged():
    state = empty_state()
    state["last_run"] = (NOW - timedelta(days=20)).isoformat()
    state["runs"] = 3
    _, _, summary = run_cycle(state, lambda q: [_candidate("org/repo")], now=NOW)
    assert summary["stale_previous_cycle"] is True


def test_state_round_trips_through_issue_body():
    fetch = lambda query: [_candidate("org/repo")]  # noqa: E731
    state, evaluations, _ = run_cycle(empty_state(), fetch, now=NOW)
    body = render_issue_body(state, evaluations, stale=False)
    assert "org/repo" in body
    restored = parse_state_from_issue_body(body)
    assert restored["evaluated"]["org/repo"]["decision"] == "propor"
    assert restored["runs"] == 1
    # Corrupt/missing state falls back to empty instead of crashing the loop.
    assert parse_state_from_issue_body("sem estado")["evaluated"] == {}
    assert parse_state_from_issue_body(None)["runs"] == 0


def test_research_queries_rotate_across_themes():
    config = {
        "queries_per_cycle": 2,
        "themes": [
            {"name": "a", "queries": ["q1", "q2"]},
            {"name": "b", "queries": ["q3", "q4"]},
        ],
    }
    assert rotating_queries(config, 0) == ["q1", "q2"]
    assert rotating_queries(config, 1) == ["q3", "q4"]
    assert rotating_queries(config, 2) == ["q1", "q2"]
    assert rotating_queries({}, 0)  # falls back to defaults, never empty
