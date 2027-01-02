from __future__ import annotations

import json
from datetime import datetime, timedelta, timezone

from app.adapters.infrastructure.agent_worker_credentials import (
    AgentWorkerCredentialStore,
)
from sqlalchemy import create_engine, text


def _store():
    engine = create_engine("sqlite+pysqlite:///:memory:")
    with engine.begin() as connection:
        connection.execute(text("""
            create table jarvis_agents (
                agent_id text primary key,
                runtime_version text not null,
                status text not null,
                available_tools text not null default '[]',
                model_provider text not null default 'unknown',
                updated_at datetime
            )
        """))
        connection.execute(text("""
            create table jarvis_agent_credentials (
                credential_id text primary key,
                agent_id text not null,
                principal_id text not null,
                token_hash text not null unique,
                available_tools text not null,
                created_at datetime not null,
                expires_at datetime not null,
                last_used_at datetime,
                revoked_at datetime
            )
        """))
    return engine, AgentWorkerCredentialStore(engine)


def test_issue_stores_only_a_hash_and_registers_the_agent():
    engine, store = _store()
    expires_at = datetime.now(timezone.utc) + timedelta(hours=2)
    with engine.begin() as connection:
        connection.execute(
            text("""insert into jarvis_agents (agent_id, runtime_version, status, available_tools)
                   values ('mini-worker-1', 'legacy', 'available', '["shell_execute"]')""")
        )

    token = store.issue(
        agent_id="mini-worker-1",
        principal_id="worker:mini-worker-1",
        available_tools=["text_reasoning"],
        expires_at=expires_at,
    )

    assert token.startswith("jarvisw_")
    with engine.connect() as connection:
        credential = connection.execute(text(
            "select token_hash, available_tools from jarvis_agent_credentials"
        )).mappings().one()
        agent = connection.execute(text(
            "select agent_id, status, available_tools from jarvis_agents"
        )).mappings().one()

    assert credential["token_hash"] != token
    assert len(credential["token_hash"]) == 64
    assert json.loads(credential["available_tools"]) == ["text_reasoning"]
    assert agent["agent_id"] == "mini-worker-1"
    assert agent["status"] == "offline"
    assert json.loads(agent["available_tools"]) == ["text_reasoning"]


def test_authenticate_resolves_server_side_agent_identity_and_capabilities():
    _, store = _store()
    token = store.issue(
        agent_id="mini-worker-2",
        principal_id="worker:mini-worker-2",
        available_tools=["text_reasoning"],
        expires_at=datetime.now(timezone.utc) + timedelta(hours=1),
    )

    principal = store.authenticate(token)

    assert principal is not None
    assert principal.agent_id == "mini-worker-2"
    assert principal.principal_id == "worker:mini-worker-2"
    assert principal.available_tools == ("text_reasoning",)


def test_authenticate_rejects_unknown_expired_and_revoked_tokens():
    engine, store = _store()
    expired = store.issue(
        agent_id="expired-worker",
        principal_id="worker:expired-worker",
        available_tools=["text_reasoning"],
        expires_at=datetime.now(timezone.utc) + timedelta(hours=1),
    )
    with engine.begin() as connection:
        connection.execute(
            text("update jarvis_agent_credentials set expires_at = :expired where token_hash = :token_hash"),
            {
                "expired": datetime.now(timezone.utc) - timedelta(seconds=1),
                "token_hash": store._token_hash(expired),
            },
        )
    revoked = store.issue(
        agent_id="revoked-worker",
        principal_id="worker:revoked-worker",
        available_tools=["text_reasoning"],
        expires_at=datetime.now(timezone.utc) + timedelta(hours=1),
    )
    store.revoke_agent("revoked-worker")
    with engine.connect() as connection:
        revoked_agent = connection.execute(
            text("select status, available_tools from jarvis_agents where agent_id = 'revoked-worker'")
        ).mappings().one()

    assert revoked_agent["status"] == "offline"
    assert json.loads(revoked_agent["available_tools"]) == []
    assert store.authenticate("jarvisw_unknown") is None
    assert store.authenticate(expired) is None
    assert store.authenticate(revoked) is None


def test_issue_rejects_unattested_capabilities():
    _, store = _store()

    try:
        store.issue(
            agent_id="mini-worker-3",
            principal_id="worker:mini-worker-3",
            available_tools=["text_reasoning", "shell_execute"],
            expires_at=datetime.now(timezone.utc) + timedelta(hours=1),
        )
    except ValueError as exc:
        assert "unsupported worker capabilities" in str(exc)
    else:
        raise AssertionError("unattested capabilities must not be provisioned")



def test_issuing_replacement_credential_revokes_the_previous_token():
    _, store = _store()
    expiry = datetime.now(timezone.utc) + timedelta(hours=1)
    first = store.issue(
        agent_id="rotating-worker",
        principal_id="worker:rotating-worker",
        available_tools=["text_reasoning"],
        expires_at=expiry,
    )
    second = store.issue(
        agent_id="rotating-worker",
        principal_id="worker:rotating-worker",
        available_tools=["text_reasoning"],
        expires_at=expiry,
    )

    assert first != second
    assert store.authenticate(first) is None
    assert store.authenticate(second) is not None


def test_credential_binds_a_trusted_model_provider_to_the_agent():
    engine, store = _store()
    token = store.issue(
        agent_id="gemini-worker",
        principal_id="worker:gemini-worker",
        available_tools=["text_reasoning"],
        expires_at=datetime.now(timezone.utc) + timedelta(hours=1),
        model_provider="gemini",
    )

    principal = store.authenticate(token)

    assert principal is not None
    assert principal.model_provider == "gemini"
    with engine.connect() as connection:
        row = connection.execute(
            text("select model_provider from jarvis_agents where agent_id = 'gemini-worker'")
        ).one()
    assert row[0] == "gemini"


def test_issue_rejects_unrecognized_model_provider():
    _, store = _store()

    try:
        store.issue(
            agent_id="invalid-provider-worker",
            principal_id="worker:invalid-provider-worker",
            available_tools=["text_reasoning"],
            expires_at=datetime.now(timezone.utc) + timedelta(hours=1),
            model_provider="not-a-provider",
        )
    except ValueError as exc:
        assert "unsupported worker model provider" in str(exc)
    else:
        raise AssertionError("unrecognized model providers must not be provisioned")


def test_credential_binds_allowlisted_android_app_provider_to_agent():
    _, store = _store()
    token = store.issue(
        agent_id="claude-worker",
        principal_id="worker:claude-worker",
        available_tools=["text_reasoning"],
        expires_at=datetime.now(timezone.utc) + timedelta(hours=1),
        model_provider="android_app:claude",
    )

    principal = store.authenticate(token)

    assert principal is not None
    assert principal.model_provider == "android_app:claude"


def test_credential_rejects_non_allowlisted_android_app_provider():
    _, store = _store()
    try:
        store.issue(
            agent_id="invalid-app-worker",
            principal_id="worker:invalid-app-worker",
            available_tools=["text_reasoning"],
            expires_at=datetime.now(timezone.utc) + timedelta(hours=1),
            model_provider="android_app:settings",
        )
    except ValueError as exc:
        assert "unsupported worker model provider" in str(exc)
    else:
        raise AssertionError("non-allowlisted Android apps must not be provisioned")


def test_model_provider_can_be_updated_without_rotating_worker_token():
    _, store = _store()
    token = store.issue(
        agent_id="provider-change-worker",
        principal_id="worker:provider-change-worker",
        available_tools=["text_reasoning"],
        expires_at=datetime.now(timezone.utc) + timedelta(hours=1),
        model_provider="groq",
    )

    store.set_model_provider("provider-change-worker", "android_app:claude")

    principal = store.authenticate(token)
    assert principal is not None
    assert principal.model_provider == "android_app:claude"


def test_model_provider_update_rejects_unknown_agent_and_provider():
    _, store = _store()
    try:
        store.set_model_provider("missing-agent", "android_app:claude")
    except ValueError as exc:
        assert "not registered" in str(exc)
    else:
        raise AssertionError("unknown agent must not be created implicitly")

    try:
        store.set_model_provider("missing-agent", "android_app:settings")
    except ValueError as exc:
        assert "unsupported worker model provider" in str(exc)
    else:
        raise AssertionError("unknown provider must be rejected")


def test_issue_accepts_ledger_capabilities_and_authenticate_returns_them():
    """ADR-010: ledger grants are opt-in per credential, never retroactive."""
    _, store = _store()
    token = store.issue(
        agent_id="ledger-worker",
        principal_id="worker:ledger-worker",
        available_tools=["text_reasoning", "agent_message.publish", "agent_message.read"],
        expires_at=datetime.now(timezone.utc) + timedelta(hours=1),
    )
    principal = store.authenticate(token)
    assert principal is not None
    assert principal.available_tools == (
        "agent_message.publish",
        "agent_message.read",
        "text_reasoning",
    )


def test_issue_rejects_unattested_ledger_capabilities():
    _, store = _store()
    try:
        store.issue(
            agent_id="ledger-worker-2",
            principal_id="worker:ledger-worker-2",
            available_tools=["agent_message.admin"],
            expires_at=datetime.now(timezone.utc) + timedelta(hours=1),
        )
    except ValueError as exc:
        assert "unsupported worker capabilities" in str(exc)
    else:
        raise AssertionError("unattested ledger capabilities must not be provisioned")


def test_authenticate_accepts_operator_generated_token_without_prefix():
    """Hash-only issuance: operator generates token_urlsafe(48) on his
    device, only the SHA-256 hash is stored. The stored credential
    must authenticate even though the token has no jarvisw_ prefix
    (Grok authorize page rejected a correct token, 27/12/2026)."""
    import hashlib
    import secrets

    engine, store = _store()
    token = secrets.token_urlsafe(48)
    assert not token.startswith("jarvisw_")
    now = datetime.now(timezone.utc)
    with engine.begin() as connection:
        connection.execute(
            text(
                "insert into jarvis_agents (agent_id, runtime_version, status,"
                " available_tools, model_provider) values ('grok', 'provisioned',"
                " 'offline', '[\"agent_message.read\"]', 'android_app:grok')"
            )
        )
        connection.execute(
            text(
                "insert into jarvis_agent_credentials (credential_id, agent_id,"
                " principal_id, token_hash, available_tools, created_at, expires_at)"
                " values ('cred-grok', 'grok', 'worker:grok', :token_hash,"
                " '[\"agent_message.read\"]', :now, :expires)"
            ),
            {
                "token_hash": hashlib.sha256(token.encode("utf-8")).hexdigest(),
                "now": now,
                "expires": now + timedelta(days=90),
            },
        )

    principal = store.authenticate(token)
    assert principal is not None
    assert principal.agent_id == "grok"
    assert principal.principal_id == "worker:grok"
    assert principal.available_tools == ("agent_message.read",)
    # Wrong bare token and weak formats stay refused.
    assert store.authenticate(secrets.token_urlsafe(48)) is None
    assert store.authenticate("short-token") is None
    assert store.authenticate("x" * 64 + "!") is None
