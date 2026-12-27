"""Public ledger MCP gateway (Claude route): per-request auth, read-only.

The gateway is mounted on the public API service only behind
JARVIS_LEDGER_MCP_GATEWAY_ENABLED (default off). These tests mount it the
same way api_server does and drive it with real MCP JSON-RPC over HTTP,
a real AgentWorkerCredentialStore (SQLite stand-in for the credential
tables) and a fake ledger service with the AgentMessageService interface.
"""
from __future__ import annotations

from contextlib import asynccontextmanager
from datetime import datetime, timedelta, timezone

import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient
from sqlalchemy import create_engine, text
from sqlalchemy.pool import StaticPool

pytest.importorskip("mcp")

import app.adapters.edge.jarvis_ledger_mcp as gateway_module
from app.adapters.edge.jarvis_ledger_mcp import (
    GATEWAY_READ_TOOLS,
    create_ledger_gateway,
    ledger_gateway_enabled,
)
from app.adapters.infrastructure.agent_worker_credentials import (
    AgentWorkerCredentialStore,
)
from app.adapters.infrastructure.routers.agent_messages import RESERVED_AGENT_NAMES

OWNER = "owner-1"


class FakeLedgerService:
    def __init__(self, engine):
        self.engine = engine

    def list_messages_page(self, **kwargs):
        return {
            "messages": [
                {
                    "message_id": "m1",
                    "sender_agent": "muse",
                    "recipient_agent": "claude",
                    "content": "ola claude",
                    "visible_to": kwargs.get("visible_to_agent"),
                    "owner_id": kwargs.get("owner_id"),
                }
            ],
            "next_cursor": None,
            "has_more": False,
        }

    def get_message(self, message_id, owner_id=None):
        return {
            "message_id": message_id,
            "sender_agent": "muse",
            "recipient_agent": "claude",
            "content": "ola claude",
        }


def _engine():
    engine = create_engine(
        "sqlite://",
        connect_args={"check_same_thread": False},
        poolclass=StaticPool,
    )
    with engine.begin() as connection:
        connection.execute(
            text(
                "CREATE TABLE jarvis_agents (agent_id TEXT PRIMARY KEY, "
                "runtime_version TEXT, status TEXT, model_provider TEXT, "
                "available_tools TEXT, updated_at TIMESTAMP)"
            )
        )
        connection.execute(
            text(
                "CREATE TABLE jarvis_agent_credentials (credential_id TEXT "
                "PRIMARY KEY, agent_id TEXT, principal_id TEXT, token_hash "
                "TEXT, available_tools TEXT, created_at TIMESTAMP, "
                "expires_at TIMESTAMP, revoked_at TIMESTAMP, "
                "last_used_at TIMESTAMP)"
            )
        )
    return engine


def _issue(engine, agent_id, tools):
    return AgentWorkerCredentialStore(engine).issue(
        agent_id=agent_id,
        principal_id=OWNER,
        available_tools=tools,
        expires_at=datetime.now(timezone.utc) + timedelta(days=30),
    )


@pytest.fixture()
def gateway_client(monkeypatch):
    monkeypatch.setattr(gateway_module, "AgentMessageService", FakeLedgerService)
    engine = _engine()
    gateway = create_ledger_gateway(engine=engine, owner_id=OWNER)

    @asynccontextmanager
    async def lifespan(_app):
        async with gateway.lifespan():
            yield

    app = FastAPI(lifespan=lifespan)
    app.mount("/mcp/ledger", gateway.app)
    with TestClient(app, raise_server_exceptions=False) as client:
        yield client, engine


def _rpc(client, token, method, params=None, request_id=1):
    headers = {"Accept": "application/json, text/event-stream"}
    if token:
        headers["Authorization"] = f"Bearer {token}"
    return client.post(
        "/mcp/ledger/",
        headers=headers,
        json={
            "jsonrpc": "2.0",
            "id": request_id,
            "method": method,
            "params": params or {},
        },
    )


def test_gateway_flag_defaults_off():
    assert ledger_gateway_enabled({}) is False
    assert ledger_gateway_enabled({"JARVIS_LEDGER_MCP_GATEWAY_ENABLED": "0"}) is False
    assert ledger_gateway_enabled({"JARVIS_LEDGER_MCP_GATEWAY_ENABLED": "true"}) is True


def test_claude_name_is_reserved_for_worker_principals():
    assert {"muse", "chatgpt", "claude"} <= RESERVED_AGENT_NAMES


def test_no_token_and_bad_token_fail_closed(gateway_client):
    client, _engine = gateway_client
    assert _rpc(client, None, "tools/list").status_code == 401
    assert _rpc(client, "jarvisw_" + "x" * 48, "tools/list").status_code == 401


def test_token_without_read_grant_is_refused(gateway_client):
    client, engine = gateway_client
    token = _issue(engine, "claude", ["text_reasoning"])
    assert _rpc(client, token, "tools/list").status_code == 403


def test_read_only_tools_and_identity_from_principal(gateway_client):
    client, engine = gateway_client
    # Even with the publish grant on the credential, the gateway exposes
    # only the read tools in this slice.
    token = _issue(
        engine, "claude", ["agent_message.read", "agent_message.publish"]
    )
    init = _rpc(
        client,
        token,
        "initialize",
        {
            "protocolVersion": "2025-03-26",
            "capabilities": {},
            "clientInfo": {"name": "test", "version": "1"},
        },
    )
    assert init.status_code == 200

    tools = _rpc(client, token, "tools/list", request_id=2)
    assert tools.status_code == 200
    names = [tool["name"] for tool in tools.json()["result"]["tools"]]
    assert sorted(names) == sorted(GATEWAY_READ_TOOLS)
    assert "jarvis_message_publish" not in names
    assert "jarvis_message_supersede" not in names

    call = _rpc(
        client,
        token,
        "tools/call",
        {"name": "jarvis_message_list", "arguments": {"limit": 5}},
        request_id=3,
    )
    assert call.status_code == 200
    structured = call.json()["result"]["structuredContent"]
    assert structured["messages"][0]["visible_to"] == "claude"


def test_revoked_token_fails_closed(gateway_client):
    client, engine = gateway_client
    token = _issue(engine, "claude", ["agent_message.read"])
    assert _rpc(client, token, "tools/list").status_code == 200
    AgentWorkerCredentialStore(engine).revoke_agent("claude")
    assert _rpc(client, token, "tools/list").status_code == 401


@pytest.fixture()
def gateway_client_no_owner(monkeypatch):
    """Gateway with no JARVIS_LEDGER_WORKER_OWNER_ID: null scope."""
    monkeypatch.setattr(gateway_module, "AgentMessageService", FakeLedgerService)
    monkeypatch.delenv("JARVIS_LEDGER_WORKER_OWNER_ID", raising=False)
    engine = _engine()
    gateway = create_ledger_gateway(engine=engine, owner_id=None)

    @asynccontextmanager
    async def lifespan(_app):
        async with gateway.lifespan():
            yield

    app = FastAPI(lifespan=lifespan)
    app.mount("/mcp/ledger", gateway.app)
    with TestClient(app, raise_server_exceptions=False) as client:
        yield client, engine


def test_absent_owner_is_null_scope_not_503(gateway_client_no_owner):
    client, engine = gateway_client_no_owner
    # No token and invalid token are 401 even without a configured
    # owner: authentication runs before any owner scoping.
    assert _rpc(client, None, "tools/list").status_code == 401
    assert _rpc(client, "jarvisw_" + "x" * 48, "tools/list").status_code == 401

    token = _issue(engine, "claude", ["agent_message.read", "agent_message.publish"])
    init = _rpc(
        client,
        token,
        "initialize",
        {
            "protocolVersion": "2025-03-26",
            "capabilities": {},
            "clientInfo": {"name": "test", "version": "1"},
        },
    )
    assert init.status_code == 200

    # Read-only by construction even in the null scope.
    tools = _rpc(client, token, "tools/list", request_id=2)
    names = [tool["name"] for tool in tools.json()["result"]["tools"]]
    assert sorted(names) == sorted(GATEWAY_READ_TOOLS)

    call = _rpc(
        client,
        token,
        "tools/call",
        {"name": "jarvis_message_list", "arguments": {"limit": 5}},
        request_id=3,
    )
    assert call.status_code == 200
    structured = call.json()["result"]["structuredContent"]
    # Null scope reaches the service as owner_id=None and visibility
    # stays bound to the authenticated agent.
    assert structured["messages"][0]["owner_id"] is None
    assert structured["messages"][0]["visible_to"] == "claude"
