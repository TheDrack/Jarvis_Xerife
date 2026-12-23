# -*- coding: utf-8 -*-
"""Testes dos controles determinísticos fora do modelo (NOCA-inspired)."""

from app.domain.orchestration.action_controls import (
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


from app.domain.orchestration.action_controls import (
    AssessmentStatus,
    assess_completion,
)


def test_self_declaration_without_evidence_is_rejected():
    verdict = assess_completion("muse", CompletionClaim("feito", []))
    assert verdict.status is AssessmentStatus.REJECTED
    assert not verdict.is_verified


def test_self_declaration_with_own_word_only_is_unverified_not_blocked():
    verdict = assess_completion(
        "muse", CompletionClaim("feito", ["nota do proprio executor"])
    )
    assert verdict.status is AssessmentStatus.UNVERIFIED
    assert verdict.basis == "self_declaration"


def test_self_with_independent_evidence_is_verified():
    for ref in ("ci:pytest-3-checks", "health:render-ok", "read-back:ledger-1",
                "pr:952", "commit:abc123", "receipt:chatgpt:msg-1"):
        verdict = assess_completion("muse", CompletionClaim("feito", [ref]))
        assert verdict.status is AssessmentStatus.VERIFIED, ref
        assert verdict.basis == "independent_evidence"


def test_own_receipt_is_not_independent_evidence():
    verdict = assess_completion(
        "muse", CompletionClaim("feito", ["receipt:muse:msg-1"])
    )
    assert verdict.status is AssessmentStatus.UNVERIFIED


def test_distinct_assessor_is_verified():
    verdict = assess_completion(
        "muse", CompletionClaim("feito", ["relatorio"]),
        assessor_id="chatgpt",
    )
    assert verdict.status is AssessmentStatus.VERIFIED
    assert verdict.basis == "distinct_assessor"


def test_assessor_equal_to_executor_does_not_count():
    verdict = assess_completion(
        "muse", CompletionClaim("feito", ["relatorio"]),
        assessor_id=" Muse ",
    )
    assert verdict.status is AssessmentStatus.UNVERIFIED


def test_distinct_assessor_cannot_bless_empty_claim():
    verdict = assess_completion(
        "muse", CompletionClaim("feito", []), assessor_id="chatgpt"
    )
    assert verdict.status is AssessmentStatus.REJECTED


def test_empty_executor_is_rejected_and_verdict_serializes():
    verdict = assess_completion("  ", CompletionClaim("feito", ["ci:x"]))
    assert verdict.status is AssessmentStatus.REJECTED
    payload = assess_completion(
        "muse", CompletionClaim("feito", ["ci:x"])
    ).to_dict()
    assert payload["status"] == "verified"
    assert payload["executor"] == "muse"
