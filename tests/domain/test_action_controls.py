# -*- coding: utf-8 -*-
"""Testes dos controles determinísticos fora do modelo (NOCA-inspired)."""

from app.domain.orchestration.action_controls import (
    CallApproval,
    CompletionClaim,
    NextStep,
    ObservationRef,
    Outcome,
    canonical_hash,
    decide_next_step,
    observation_still_valid,
)


def test_canonical_hash_ignores_key_order():
    assert canonical_hash({"a": 1, "b": 2}) == canonical_hash({"b": 2, "a": 1})
    assert canonical_hash({"a": 1}) != canonical_hash({"a": 2})


def test_observation_binding_rejects_stale_frame():
    planned = ObservationRef.of("frame-1", {"app": "youtube", "focus": "play"})
    same = ObservationRef.of("frame-1", {"focus": "play", "app": "youtube"})
    changed = ObservationRef.of("frame-1", {"app": "youtube", "focus": "pause"})
    newer = ObservationRef.of("frame-2", {"app": "youtube", "focus": "play"})
    assert observation_still_valid(planned, same)
    assert not observation_still_valid(planned, changed)
    assert not observation_still_valid(planned, newer)


def test_approval_covers_only_exact_call():
    approval = CallApproval.for_call("open_app", {"package": "com.x"}, approved_by="comandante")
    assert approval.covers("open_app", {"package": "com.x"})
    assert not approval.covers("open_app", {"package": "com.y"})
    assert not approval.covers("shell", {"package": "com.x"})


def test_unknown_outcome_reconciles_never_retries():
    assert decide_next_step(Outcome.SUCCEEDED, idempotency_key="k") is NextStep.DONE
    assert decide_next_step(Outcome.FAILED_NO_EFFECT, idempotency_key=None) is NextStep.RETRY
    assert decide_next_step(Outcome.UNKNOWN, idempotency_key="k") is NextStep.RECONCILE
    assert decide_next_step(Outcome.UNKNOWN, idempotency_key=None) is NextStep.RECONCILE


def test_completion_requires_evidence():
    assert CompletionClaim("feito", ["ledger:msg-1"]).is_proven()
    assert not CompletionClaim("feito", []).is_proven()
    assert not CompletionClaim("feito", ["  "]).is_proven()
    assert not CompletionClaim("", ["ledger:msg-1"]).is_proven()
