# -*- coding: utf-8 -*-
"""Gate de produção do SafetyGuardian: aprovação por digest.

Ação de alto risco só passa com aprovação ligada ao digest exato de
(action_type, arguments) e dentro da validade. Booleano solto, digest de
outros argumentos e aprovação expirada recusam (fail-closed).
"""

import time
from unittest.mock import patch

from app.domain.orchestration.action_controls import DigestApproval
from app.domain.services.safety_guardian import SafetyGuardian


def _guardian(tmp_path):
    with patch(
        "app.domain.services.safety_guardian._AUDIT_LOG_FILE",
        tmp_path / "audit.jsonl",
    ):
        guardian = SafetyGuardian.__new__(SafetyGuardian)
        guardian._policies = {}
        guardian._quotas = {
            "max_api_calls_per_minute": 60,
            "max_compute_seconds_per_task": 300,
            "max_storage_write_mb": 500,
        }
        guardian._emergency_tokens = []
        guardian._emergency_stop_active = False
        guardian._resource_counters = {
            "api_calls_this_minute": 0.0,
            "api_window_start": time.time(),
            "compute_seconds_running": 0.0,
            "storage_written_mb": 0.0,
        }
        return guardian


def _approval(action, arguments, ttl=300, now=None):
    return DigestApproval.issue(
        action, arguments, ttl_seconds=ttl, approver="comandante", now=now
    ).to_dict()


def test_high_risk_with_exact_digest_approval_allowed(tmp_path):
    guardian = _guardian(tmp_path)
    arguments = {"service": "Jarvis-api", "commit": "abc123"}
    allowed, reason = guardian.validate_action(
        "deploy_production",
        {
            "arguments": arguments,
            "digest_approval": _approval("deploy_production", arguments),
        },
    )
    assert (allowed, reason) == (True, "allowed")


def test_high_risk_boolean_approval_no_longer_suffices(tmp_path):
    guardian = _guardian(tmp_path)
    allowed, reason = guardian.validate_action(
        "deploy_production",
        {"arguments": {"service": "Jarvis-api"}, "explicit_approval": True},
    )
    assert allowed is False
    assert "approval_missing" in reason


def test_high_risk_changed_argument_requires_new_approval(tmp_path):
    guardian = _guardian(tmp_path)
    approved_args = {"service": "Jarvis-api", "commit": "abc123"}
    allowed, reason = guardian.validate_action(
        "deploy_production",
        {
            # Aprovou abc123, tentou executar def456 com a mesma aprovação.
            "arguments": {"service": "Jarvis-api", "commit": "def456"},
            "digest_approval": _approval("deploy_production", approved_args),
        },
    )
    assert allowed is False
    assert "approval_digest_mismatch" in reason


def test_high_risk_expired_approval_denied(tmp_path):
    guardian = _guardian(tmp_path)
    arguments = {"path": "/tmp/x"}
    allowed, reason = guardian.validate_action(
        "delete_file",
        {
            "arguments": arguments,
            "digest_approval": _approval(
                "delete_file", arguments, ttl=60, now=time.time() - 3600
            ),
        },
    )
    assert allowed is False
    assert "approval_expired" in reason


def test_high_risk_approval_for_other_action_denied(tmp_path):
    guardian = _guardian(tmp_path)
    arguments = {"path": "/tmp/x"}
    allowed, reason = guardian.validate_action(
        "delete_file",
        {
            "arguments": arguments,
            "digest_approval": _approval("overwrite_core", arguments),
        },
    )
    assert allowed is False
    assert "approval_action_mismatch" in reason


def test_arguments_default_to_context_without_approval_keys(tmp_path):
    guardian = _guardian(tmp_path)
    arguments = {"path": "/tmp/x"}
    allowed, _ = guardian.validate_action(
        "delete_file",
        {**arguments, "digest_approval": _approval("delete_file", arguments)},
    )
    assert allowed is True


def test_safe_action_unchanged_without_approval(tmp_path):
    guardian = _guardian(tmp_path)
    assert guardian.validate_action("read_file", {"path": "/tmp/x"}) == (
        True,
        "allowed",
    )
