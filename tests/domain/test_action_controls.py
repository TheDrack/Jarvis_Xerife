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


# --- Aprovação por digest (item 2) -------------------------------------

from app.domain.orchestration.action_controls import (
    DigestApproval,
    arguments_digest,
    verify_digest_approval,
)

_T0 = 1_700_000_000.0


def test_digest_approval_accepts_exact_arguments():
    args = {"service": "Jarvis-api", "env": {"FLAG": "on"}}
    approval = DigestApproval.issue(
        "deploy_production", args, ttl_seconds=300, approver="comandante", now=_T0
    )
    ok, reason = verify_digest_approval(
        approval.to_dict(), "deploy_production", args, now=_T0 + 10
    )
    assert (ok, reason) == (True, "ok")
    # Ordem das chaves não muda o digest.
    reordered = {"env": {"FLAG": "on"}, "service": "Jarvis-api"}
    ok, _ = verify_digest_approval(approval, "deploy_production", reordered, now=_T0 + 10)
    assert ok


def test_digest_approval_rejects_changed_argument():
    approval = DigestApproval.issue(
        "deploy_production", {"service": "Jarvis-api"}, ttl_seconds=300, now=_T0
    )
    ok, reason = verify_digest_approval(
        approval, "deploy_production", {"service": "outro"}, now=_T0 + 10
    )
    assert (ok, reason) == (False, "approval_digest_mismatch")
    # Argumento a mais também é outra ação.
    ok, reason = verify_digest_approval(
        approval,
        "deploy_production",
        {"service": "Jarvis-api", "force": True},
        now=_T0 + 10,
    )
    assert (ok, reason) == (False, "approval_digest_mismatch")


def test_digest_approval_rejects_other_action_same_arguments():
    approval = DigestApproval.issue("standby", {"delay_s": 0}, ttl_seconds=300, now=_T0)
    ok, reason = verify_digest_approval(approval, "wake", {"delay_s": 0}, now=_T0 + 10)
    assert (ok, reason) == (False, "approval_action_mismatch")


def test_digest_approval_expires():
    approval = DigestApproval.issue("delete_file", {"path": "/tmp/x"}, ttl_seconds=60, now=_T0)
    ok, reason = verify_digest_approval(
        approval, "delete_file", {"path": "/tmp/x"}, now=_T0 + 60
    )
    assert (ok, reason) == (False, "approval_expired")
    ok, reason = verify_digest_approval(
        approval, "delete_file", {"path": "/tmp/x"}, now=_T0 - 3600
    )
    assert (ok, reason) == (False, "approval_not_yet_valid")


def test_digest_approval_missing_or_malformed_fails_closed():
    assert verify_digest_approval(None, "delete_file", {}, now=_T0) == (
        False,
        "approval_missing",
    )
    assert verify_digest_approval(True, "delete_file", {}, now=_T0) == (
        False,
        "approval_malformed",
    )
    forged = {
        "action": "delete_file",
        "arguments_digest": "0" * 64,
        "approved_at": _T0,
        "expires_at": _T0 + 300,
    }
    ok, reason = verify_digest_approval(forged, "delete_file", {}, now=_T0 + 1)
    assert (ok, reason) == (False, "approval_digest_mismatch")


def test_digest_approval_ttl_capped():
    import pytest

    with pytest.raises(ValueError):
        DigestApproval.issue("delete_file", {}, ttl_seconds=25 * 3600, now=_T0)
    with pytest.raises(ValueError):
        DigestApproval.issue("delete_file", {}, ttl_seconds=0, now=_T0)
    # Janela forjada longa demais também recusa na verificação.
    approval = DigestApproval(
        action="delete_file",
        arguments_digest=arguments_digest("delete_file", {}),
        approved_at=_T0,
        expires_at=_T0 + 48 * 3600,
    )
    ok, reason = verify_digest_approval(approval, "delete_file", {}, now=_T0 + 1)
    assert (ok, reason) == (False, "approval_window_too_long")


def test_arguments_digest_matches_projector_canonical_vector():
    # Mesmo vetor do DigestApprovalTest.java do projetor: JSON canônico
    # idêntico nos dois lados para tipos JSON comuns.
    assert arguments_digest("standby", {"action": "standby", "delay_s": 0}) == (
        "5f5b56867cb8b929fb805d4ec2faf74e1258aff3749951b1614baa6ff8331cdc"
    )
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
