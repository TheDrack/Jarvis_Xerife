"""Tests for the multi-agent environment checker (scripts/check_multiagent_env.py).

The checker must stay read-only, report presence instead of values, and never
leak a configured secret into its report.
"""
from __future__ import annotations

import json
import sys
from pathlib import Path

import pytest

ROOT = Path(__file__).resolve().parents[2]
if str(ROOT) not in sys.path:  # `python -m pytest` from the repo root already covers this
    sys.path.insert(0, str(ROOT))

import scripts.check_multiagent_env as checker  # noqa: E402

CONFIGURED_VARS = (
    "JARVIS_MINI_AGENT_ENABLED",
    "SUPABASE_URL",
    "SUPABASE_SERVICE_ROLE_KEY",
    "JARVIS_TASK_QUEUE_API_URL",
    "JARVIS_TASK_QUEUE_API_TOKEN",
    "JARVIS_TASK_QUEUE_WORKER_TOKEN",
    "JARVIS_TASK_QUEUE_WORKER_TOKEN_MINI_FREELLMAPI_1",
    "JARVIS_TASK_QUEUE_WORKER_TOKEN_MINI_FREELLMAPI_2",
    "JARVIS_TASK_QUEUE_WORKER_TOKEN_JARVIS_MOBILE",
    "JARVIS_TASK_QUEUE_WORKER_TOKEN_JARVIS_MOBILE_1",
    "JARVIS_TASK_QUEUE_WORKER_TOKEN_JARVIS_MOBILE_2",
    "JARVIS_AGENT_REMOTE_INFERENCE",
    "JARVIS_AGENT_REMOTE_INFERENCE_JARVIS_MOBILE",
    "JARVIS_AGENT_REMOTE_INFERENCE_JARVIS_MOBILE_1",
    "JARVIS_AGENT_REMOTE_INFERENCE_JARVIS_MOBILE_2",
    "JARVIS_AGENT_MODEL_PROVIDER_JARVIS_MOBILE_1",
    "JARVIS_AGENT_MODEL_PROVIDER_JARVIS_MOBILE_2",
    "FREELLMAPI_API_KEY_JARVIS_MOBILE_1",
    "FREELLMAPI_API_KEY_JARVIS_MOBILE_2",
    "FREELLMAPI_BASE_URL_JARVIS_MOBILE_1",
    "FREELLMAPI_BASE_URL_JARVIS_MOBILE_2",
    "FREELLMAPI_MODEL_JARVIS_MOBILE_1",
    "FREELLMAPI_MODEL_JARVIS_MOBILE_2",
    "JARVIS_TASK_QUEUE_USERNAME",
    "JARVIS_TASK_QUEUE_PASSWORD",
    "FREELLMAPI_API_KEY",
    "GROQ_API_KEY",
    "VENICE_API_KEY",
)


@pytest.fixture
def clean_env(monkeypatch):
    for name in (*CONFIGURED_VARS, *checker.OPTIONAL):
        monkeypatch.delenv(name, raising=False)
    return monkeypatch


def run_cli(capsys, *argv: str) -> tuple[dict, str]:
    monkeypatch_argv = ["check_multiagent_env.py", *argv]
    original = sys.argv
    sys.argv = monkeypatch_argv
    try:
        exit_code = checker.main()
    finally:
        sys.argv = original
    output = capsys.readouterr().out
    report = json.loads(output)
    report["exit_code"] = exit_code
    return report, output


def test_without_configuration_the_verdict_is_blocked(clean_env, capsys):
    report, _ = run_cli(capsys)
    assert report["verdict"] == "blocked"
    assert report["exit_code"] == 1
    assert report["groups"]["queue_access"] == "missing"
    assert report["groups"]["inference_credential"] == "missing"
    assert report["groups"]["worker_opt_in"] == "disabled"
    assert len(report["blockers"]) == 3


def test_supabase_only_configuration_is_blocked_after_service_role_removal(
    clean_env, capsys
):
    """SUPABASE_URL/SUPABASE_SERVICE_ROLE_KEY alone must not read as ready.

    The service-role fallback was removed from the worker runtime
    (ADR-008 §2.4), so the checker must report queue access as missing
    and block the verdict instead of reporting a legacy ready state.
    """
    clean_env.setenv("JARVIS_MINI_AGENT_ENABLED", "true")
    clean_env.setenv("SUPABASE_URL", "https://example.supabase.co")
    clean_env.setenv("SUPABASE_SERVICE_ROLE_KEY", "service-role-value")
    clean_env.setenv("GROQ_API_KEY", "groq-value")

    report, output = run_cli(capsys)

    assert report["verdict"] == "blocked"
    assert report["exit_code"] == 1
    assert report["groups"]["queue_access"] == "missing"
    assert report["groups"]["queue_access_is_legacy"] is False
    assert report["groups"]["inference_credential"] == ["GROQ_API_KEY"]
    assert any("no queue access configured" in blocker for blocker in report["blockers"])
    assert "service-role-value" not in output


def test_http_token_configuration_is_accepted(clean_env, capsys):
    clean_env.setenv("JARVIS_MINI_AGENT_ENABLED", "1")
    clean_env.setenv("JARVIS_TASK_QUEUE_API_URL", "https://queue.example")
    clean_env.setenv("JARVIS_TASK_QUEUE_WORKER_TOKEN", "worker-token-value")
    clean_env.setenv("VENICE_API_KEY", "venice-value")

    report, _ = run_cli(capsys)

    assert report["verdict"] == "ready"
    assert report["groups"]["queue_access"] == "http_worker_token"
    assert report["groups"]["queue_access_is_legacy"] is False


def test_report_never_contains_secret_values(clean_env, capsys):
    secrets = {
        "SUPABASE_URL": "https://example.supabase.co",
        "SUPABASE_SERVICE_ROLE_KEY": "super-secret-service-role",
        "GROQ_API_KEY": "super-secret-groq",
        "JARVIS_TASK_QUEUE_API_URL": "https://queue.example",
    }
    for name, value in secrets.items():
        clean_env.setenv(name, value)
    clean_env.setenv("JARVIS_MINI_AGENT_ENABLED", "true")

    _, output = run_cli(capsys)

    for name, value in secrets.items():
        if name.endswith("URL"):
            continue  # unavoidable: it is the target, not a credential
        assert value not in output, f"{name} must not appear in the report"


def test_probe_without_api_url_reports_the_gap(clean_env, capsys):
    report, _ = run_cli(capsys, "--probe")
    assert report["probe"]["error"].startswith("no API URL provided")



def test_http_configuration_without_worker_token_is_not_ready(clean_env, capsys):
    clean_env.setenv("JARVIS_MINI_AGENT_ENABLED", "true")
    clean_env.setenv("JARVIS_TASK_QUEUE_API_URL", "https://queue.example")
    clean_env.setenv("GROQ_API_KEY", "groq-value")

    report, _ = run_cli(capsys)

    assert report["verdict"] == "blocked"
    assert report["groups"]["queue_access"] == "missing"



def test_http_worker_identity_is_preferred_over_legacy_service_role(clean_env, capsys):
    clean_env.setenv("JARVIS_MINI_AGENT_ENABLED", "true")
    clean_env.setenv("JARVIS_TASK_QUEUE_API_URL", "https://queue.example")
    clean_env.setenv("JARVIS_TASK_QUEUE_WORKER_TOKEN", "worker-token")
    clean_env.setenv("SUPABASE_URL", "https://example.supabase.co")
    clean_env.setenv("SUPABASE_SERVICE_ROLE_KEY", "legacy-service-role")
    clean_env.setenv("GROQ_API_KEY", "groq-value")

    report, _ = run_cli(capsys)

    assert report["groups"]["queue_access"] == "http_worker_token"
    assert report["groups"]["queue_access_is_legacy"] is False



def test_multi_slot_http_runtime_requires_one_token_per_agent(clean_env, capsys):
    clean_env.setenv("JARVIS_MINI_AGENT_ENABLED", "true")
    clean_env.setenv("JARVIS_MINI_AGENT_WORKERS", "2")
    clean_env.setenv("JARVIS_AGENT_ID", "mini-freellmapi-1")
    clean_env.setenv("JARVIS_TASK_QUEUE_API_URL", "https://queue.example")
    clean_env.setenv("JARVIS_TASK_QUEUE_WORKER_TOKEN", "shared-token")
    clean_env.setenv("GROQ_API_KEY", "groq-value")

    report, _ = run_cli(capsys)

    assert report["verdict"] == "blocked"
    assert report["groups"]["queue_access"] == "missing"


def test_multi_slot_http_runtime_accepts_distinct_agent_tokens(clean_env, capsys):
    clean_env.setenv("JARVIS_MINI_AGENT_ENABLED", "true")
    clean_env.setenv("JARVIS_MINI_AGENT_WORKERS", "2")
    clean_env.setenv("JARVIS_AGENT_ID", "mini-freellmapi-1")
    clean_env.setenv("JARVIS_TASK_QUEUE_API_URL", "https://queue.example")
    clean_env.setenv("JARVIS_TASK_QUEUE_WORKER_TOKEN_MINI_FREELLMAPI_1", "token-one")
    clean_env.setenv("JARVIS_TASK_QUEUE_WORKER_TOKEN_MINI_FREELLMAPI_2", "token-two")
    clean_env.setenv("GROQ_API_KEY", "groq-value")

    report, _ = run_cli(capsys)

    assert report["verdict"] == "ready"
    assert report["groups"]["queue_access"] == "http_worker_token"
    assert report["variables"]["JARVIS_TASK_QUEUE_WORKER_TOKEN_MINI_FREELLMAPI_1"] is True
    assert report["variables"]["JARVIS_TASK_QUEUE_WORKER_TOKEN_MINI_FREELLMAPI_2"] is True


def test_per_agent_vendor_api_credentials_are_recognized_without_global_keys(clean_env, capsys):
    clean_env.setenv("JARVIS_MINI_AGENT_ENABLED", "true")
    clean_env.setenv("JARVIS_MINI_AGENT_WORKERS", "2")
    clean_env.setenv("JARVIS_AGENT_ID", "jarvis-mobile")
    clean_env.setenv("JARVIS_TASK_QUEUE_API_URL", "https://queue.example")
    clean_env.setenv("JARVIS_TASK_QUEUE_WORKER_TOKEN_JARVIS_MOBILE_1", "token-one")
    clean_env.setenv("JARVIS_TASK_QUEUE_WORKER_TOKEN_JARVIS_MOBILE_2", "token-two")
    clean_env.setenv("JARVIS_AGENT_REMOTE_INFERENCE_JARVIS_MOBILE_1", "false")
    clean_env.setenv("JARVIS_AGENT_MODEL_PROVIDER_JARVIS_MOBILE_1", "gemini")
    clean_env.setenv("FREELLMAPI_API_KEY_JARVIS_MOBILE_1", "gemini-secret")
    clean_env.setenv("FREELLMAPI_BASE_URL_JARVIS_MOBILE_1", "https://generativelanguage.googleapis.com/v1beta")
    clean_env.setenv("FREELLMAPI_MODEL_JARVIS_MOBILE_1", "gemini-model")
    clean_env.setenv("JARVIS_AGENT_REMOTE_INFERENCE_JARVIS_MOBILE_2", "false")
    clean_env.setenv("JARVIS_AGENT_MODEL_PROVIDER_JARVIS_MOBILE_2", "xai")
    clean_env.setenv("FREELLMAPI_API_KEY_JARVIS_MOBILE_2", "xai-secret")
    clean_env.setenv("FREELLMAPI_BASE_URL_JARVIS_MOBILE_2", "https://api.x.ai/v1")
    clean_env.setenv("FREELLMAPI_MODEL_JARVIS_MOBILE_2", "grok-model")

    report, output = run_cli(capsys)

    assert report["verdict"] == "ready"
    assert report["groups"]["queue_access"] == "http_worker_token"
    assert report["groups"]["inference_by_agent"] == {
        "jarvis-mobile-1": "gemini",
        "jarvis-mobile-2": "xai",
    }
    assert report["variables"]["FREELLMAPI_API_KEY_JARVIS_MOBILE_1"] is True
    assert report["variables"]["FREELLMAPI_API_KEY_JARVIS_MOBILE_2"] is True
    assert "gemini-secret" not in output and "xai-secret" not in output


def test_server_side_inference_does_not_require_a_local_provider_key(clean_env, capsys):
    clean_env.setenv("JARVIS_MINI_AGENT_ENABLED", "true")
    clean_env.setenv("JARVIS_AGENT_ID", "jarvis-mobile")
    clean_env.setenv("JARVIS_TASK_QUEUE_API_URL", "https://queue.example")
    clean_env.setenv("JARVIS_TASK_QUEUE_WORKER_TOKEN_JARVIS_MOBILE", "worker-token")
    clean_env.setenv("JARVIS_AGENT_REMOTE_INFERENCE_JARVIS_MOBILE", "true")

    report, _ = run_cli(capsys)

    assert report["verdict"] == "ready"
    assert report["groups"]["inference_by_agent"] == {"jarvis-mobile": "server_remote"}


def test_android_app_provider_requires_live_accessibility_bridge(clean_env, capsys, monkeypatch):
    clean_env.setenv("JARVIS_MINI_AGENT_ENABLED", "true")
    clean_env.setenv("JARVIS_AGENT_ID", "jarvis-termux-mini-1")
    clean_env.setenv("JARVIS_TASK_QUEUE_API_URL", "https://queue.example")
    clean_env.setenv("JARVIS_TASK_QUEUE_WORKER_TOKEN_JARVIS_TERMUX_MINI_1", "worker-token")
    clean_env.setenv("JARVIS_AGENT_REMOTE_INFERENCE_JARVIS_TERMUX_MINI_1", "false")
    clean_env.setenv("JARVIS_AGENT_MODEL_PROVIDER_JARVIS_TERMUX_MINI_1", "android_app:claude")
    monkeypatch.setattr(checker, "android_accessibility_ready", lambda: True)

    report, _ = run_cli(capsys)

    assert report["verdict"] == "ready"
    assert report["groups"]["inference_by_agent"] == {
        "jarvis-termux-mini-1": "android_app:claude"
    }


def test_android_app_provider_is_blocked_when_accessibility_service_is_off(clean_env, capsys, monkeypatch):
    clean_env.setenv("JARVIS_MINI_AGENT_ENABLED", "true")
    clean_env.setenv("JARVIS_AGENT_ID", "jarvis-termux-mini-1")
    clean_env.setenv("JARVIS_TASK_QUEUE_API_URL", "https://queue.example")
    clean_env.setenv("JARVIS_TASK_QUEUE_WORKER_TOKEN_JARVIS_TERMUX_MINI_1", "worker-token")
    clean_env.setenv("JARVIS_AGENT_REMOTE_INFERENCE_JARVIS_TERMUX_MINI_1", "false")
    clean_env.setenv("JARVIS_AGENT_MODEL_PROVIDER_JARVIS_TERMUX_MINI_1", "android_app:claude")
    monkeypatch.setattr(checker, "android_accessibility_ready", lambda: False)

    report, _ = run_cli(capsys)

    assert report["verdict"] == "blocked"
    assert report["groups"]["inference_by_agent"] == {}
    assert report["blockers"]


def test_android_app_provider_rejects_unknown_app_id(clean_env, capsys, monkeypatch):
    clean_env.setenv("JARVIS_MINI_AGENT_ENABLED", "true")
    clean_env.setenv("JARVIS_AGENT_ID", "jarvis-termux-mini-1")
    clean_env.setenv("JARVIS_TASK_QUEUE_API_URL", "https://queue.example")
    clean_env.setenv("JARVIS_TASK_QUEUE_WORKER_TOKEN_JARVIS_TERMUX_MINI_1", "worker-token")
    clean_env.setenv("JARVIS_AGENT_REMOTE_INFERENCE_JARVIS_TERMUX_MINI_1", "false")
    clean_env.setenv("JARVIS_AGENT_MODEL_PROVIDER_JARVIS_TERMUX_MINI_1", "android_app:settings")
    monkeypatch.setattr(checker, "android_accessibility_ready", lambda: True)

    report, _ = run_cli(capsys)

    assert report["verdict"] == "blocked"
