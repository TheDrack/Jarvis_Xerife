"""Fase 2 E2E: per-agent identity, cursor polling and thin MCP layer (ADR-010).

Real FastAPI app (only the agent-messages router) via TestClient, real
AgentMessageService and real AgentWorkerCredentialStore over a SQLAlchemy
engine pointed at a local PostgreSQL 16 database with the ledger and
credential migrations applied. Worker tokens are issued for real in the
test database; no token is hard-coded and none leaves the test process.

Setup is the same as tests/multiagent/test_agent_messages_e2e_postgres.py
plus the credential migration
supabase/migrations/20261107183000_agent_worker_credentials.sql.
Without JARVIS_TASK_QUEUE_E2E_POSTGRES_URL every test in this module
skips: CI has no Postgres and must not fail because of that.

The nine integration cases:
1. two agents exchange messages simultaneously;
2. read isolation (a worker cannot read messages addressed to the other);
3. publish isolation (a worker cannot publish as the other agent, and a
   text_reasoning-only token cannot publish at all);
4. owner isolation (another owner's messages are invisible to workers);
5. revocation (revoked agent gets 401, the other agent keeps working);
6. cursor reconnection (paging through a cursor, resuming after a
   disconnect, no loss or duplication);
7. concurrent idempotent publish (two parallel publishes, one row);
8. supersede by another agent is refused, by the sender it works, and
   the human owner may supersede as supervisor;
9. thin MCP layer end to end (in-memory MCP client/server session,
   exactly four tools, identity forced by the server).
"""
from __future__ import annotations

import json
import os
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timedelta, timezone
from types import SimpleNamespace

import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient
from sqlalchemy import create_engine, text

from app.adapters.infrastructure.agent_worker_credentials import (
    AgentWorkerCredentialStore,
)
from app.adapters.infrastructure.routers.agent_messages import (
    create_agent_messages_router,
)
from app.application.services.agent_message_service import AgentMessageService
from app.multiagent.ledger_client import LedgerAgentClient, LedgerPoller

E2E_URL_ENV = "JARVIS_TASK_QUEUE_E2E_POSTGRES_URL"
OWNER = "owner-1"
GRANTS = ["text_reasoning", "agent_message.publish", "agent_message.read"]


def _normalize_pg_url(url: str) -> str:
    if url.startswith("postgres://"):
        return "postgresql+psycopg2://" + url[len("postgres://"):]
    if url.startswith("postgresql://"):
        return "postgresql+psycopg2://" + url[len("postgresql://"):]
    return url


def _truncate(engine) -> None:
    with engine.begin() as conn:
        conn.execute(text("TRUNCATE public.jarvis_agent_message_ledger CASCADE"))
        conn.execute(text("TRUNCATE public.jarvis_agent_credentials CASCADE"))
        conn.execute(text("TRUNCATE public.jarvis_agents CASCADE"))


def _count_messages(engine) -> int:
    with engine.connect() as conn:
        return conn.execute(
            text("select count(*) from public.jarvis_agent_message_ledger")
        ).scalar_one()


@pytest.fixture()
def phase2_app(monkeypatch):
    pg_url = os.environ.get(E2E_URL_ENV, "").strip()
    if not pg_url:
        pytest.skip(
            f"{E2E_URL_ENV} is not set; this module needs a local PostgreSQL "
            "with the Jarvis ledger and credential migrations applied. "
            "CI has no Postgres and must not fail here."
        )
    engine = create_engine(_normalize_pg_url(pg_url), pool_pre_ping=True)
    try:
        with engine.connect() as conn:
            conn.execute(text("select 1")).scalar_one()
            tables = {
                row[0]
                for row in conn.execute(
                    text(
                        "select table_name from information_schema.tables "
                        "where table_schema = 'public' "
                        "and table_name in ('jarvis_agent_message_ledger', "
                        "'jarvis_agent_credentials', 'jarvis_agents')"
                    )
                )
            }
    except Exception as exc:
        engine.dispose()
        pytest.fail(f"Postgres E2E database at {E2E_URL_ENV} is not usable: {exc!r}")
    if tables != {
        "jarvis_agent_message_ledger",
        "jarvis_agent_credentials",
        "jarvis_agents",
    }:
        engine.dispose()
        pytest.fail(f"Postgres E2E database is missing tables: {tables}")
    _truncate(engine)

    monkeypatch.setenv("JARVIS_TASK_QUEUE_DATABASE_URL", pg_url)
    monkeypatch.setenv("JARVIS_LEDGER_WORKER_OWNER_ID", OWNER)
    owner_holder = {"owner": OWNER}
    adapter = SimpleNamespace(engine=engine)
    app = FastAPI()
    app.include_router(
        create_agent_messages_router(
            adapter,
            lambda: SimpleNamespace(user_id=owner_holder["owner"]),
        )
    )
    store = AgentWorkerCredentialStore(engine)
    expiry = datetime.now(timezone.utc) + timedelta(hours=1)
    tokens = {
        agent: store.issue(
            agent_id=agent,
            principal_id=f"worker:{agent}",
            available_tools=GRANTS,
            expires_at=expiry,
        )
        for agent in ("muse", "chatgpt")
    }
    tokens["mini-1"] = store.issue(
        agent_id="mini-1",
        principal_id="worker:mini-1",
        available_tools=["text_reasoning"],
        expires_at=expiry,
    )
    client = TestClient(app)
    yield engine, client, tokens, store, owner_holder
    _truncate(engine)
    engine.dispose()


def _headers(token: str) -> dict[str, str]:
    return {"X-Jarvis-Worker-Token": token}


def _publish_worker(client, token, **extra):
    payload = {"message_type": "PROPOSAL", "content": "Proposta do worker."}
    payload.update(extra)
    return client.post("/v1/agent-messages", json=payload, headers=_headers(token))


def _publish_ok(client, token, **extra):
    response = _publish_worker(client, token, **extra)
    assert response.status_code == 200, response.text
    return response.json()


def test_two_agents_exchange_messages_simultaneously(phase2_app):
    _, client, tokens, _, _ = phase2_app
    proposal = _publish_ok(
        client, tokens["muse"], recipient_agent="chatgpt", content="Proposta do Muse."
    )
    assert proposal["sender_agent"] == "muse"
    assert proposal["recipient_agent"] == "chatgpt"
    assert proposal["owner_id"] == OWNER
    assert proposal["created_by"] == "muse"

    # ChatGPT sees the message addressed to it.
    response = client.get(
        "/v1/agent-messages",
        params={"recipient_agent": "chatgpt"},
        headers=_headers(tokens["chatgpt"]),
    )
    assert response.status_code == 200, response.text
    seen = {m["message_id"] for m in response.json()["messages"]}
    assert proposal["message_id"] in seen

    # ChatGPT answers; Muse sees the RESULT.
    result = _publish_ok(
        client,
        tokens["chatgpt"],
        message_type="RESULT",
        recipient_agent="muse",
        content="Resultado do ChatGPT.",
        correlation_id=proposal["message_id"],
    )
    assert result["sender_agent"] == "chatgpt"
    response = client.get(
        "/v1/agent-messages",
        params={"recipient_agent": "muse"},
        headers=_headers(tokens["muse"]),
    )
    assert response.status_code == 200, response.text
    seen = {m["message_id"] for m in response.json()["messages"]}
    assert result["message_id"] in seen


def test_read_isolation_between_agents(phase2_app):
    _, client, tokens, _, _ = phase2_app
    private = _publish_ok(
        client, tokens["muse"], recipient_agent="muse", content="So para o Muse."
    )
    broadcast = _publish_ok(client, tokens["muse"], content="Para todos.")

    # ChatGPT must not list the message addressed only to Muse.
    response = client.get(
        "/v1/agent-messages",
        params={"recipient_agent": "chatgpt"},
        headers=_headers(tokens["chatgpt"]),
    )
    assert response.status_code == 200, response.text
    seen = {m["message_id"] for m in response.json()["messages"]}
    assert private["message_id"] not in seen
    assert broadcast["message_id"] in seen

    # Asking for another agent's inbox is refused, and get is 404.
    response = client.get(
        "/v1/agent-messages",
        params={"recipient_agent": "muse"},
        headers=_headers(tokens["chatgpt"]),
    )
    assert response.status_code == 403, response.text
    got = client.get(
        f"/v1/agent-messages/{private['message_id']}",
        headers=_headers(tokens["chatgpt"]),
    )
    assert got.status_code == 404, got.text

    # The intended recipient can read it.
    got = client.get(
        f"/v1/agent-messages/{private['message_id']}", headers=_headers(tokens["muse"])
    )
    assert got.status_code == 200, got.text


def test_publish_isolation_between_agents(phase2_app):
    _, client, tokens, _, _ = phase2_app
    # Muse cannot publish claiming to be ChatGPT: the server forces the
    # sender to the token's principal.
    response = client.post(
        "/v1/agent-messages",
        json={
            "sender_agent": "chatgpt",
            "message_type": "PROPOSAL",
            "content": "Falsificacao.",
        },
        headers=_headers(tokens["muse"]),
    )
    assert response.status_code == 403, response.text

    # A text_reasoning-only token cannot publish or list at all.
    response = _publish_worker(client, tokens["mini-1"], content="Sem grant.")
    assert response.status_code == 403, response.text
    response = client.get("/v1/agent-messages", headers=_headers(tokens["mini-1"]))
    assert response.status_code == 403, response.text


def test_owner_isolation_for_workers(phase2_app):
    engine, client, tokens, _, owner_holder = phase2_app
    owner_holder["owner"] = "owner-2"
    other = client.post(
        "/v1/agent-messages",
        json={
            "sender_agent": "owner",
            "message_type": "PROPOSAL",
            "content": "Mensagem do owner-2.",
            "idempotency_key": "shared-key",
        },
    )
    assert other.status_code == 200, other.text
    owner_holder["owner"] = OWNER

    # Workers scoped to owner-1 see nothing from owner-2.
    response = client.get("/v1/agent-messages", headers=_headers(tokens["muse"]))
    assert response.status_code == 200, response.text
    assert response.json()["messages"] == []
    got = client.get(
        f"/v1/agent-messages/{other.json()['message_id']}",
        headers=_headers(tokens["muse"]),
    )
    assert got.status_code == 404, got.text

    # The same idempotency key under owner-1 is refused: the key is owned
    # by owner-2, not silently reused and not duplicated either.
    response = client.post(
        "/v1/agent-messages",
        json={
            "message_type": "PROPOSAL",
            "content": "Chave compartilhada.",
            "idempotency_key": "shared-key",
        },
        headers=_headers(tokens["muse"]),
    )
    assert response.status_code == 403, response.text
    assert _count_messages(engine) == 1


def test_revocation_blocks_one_agent_only(phase2_app):
    _, client, tokens, store, _ = phase2_app
    _publish_ok(client, tokens["chatgpt"], content="Antes da revogacao.")
    assert store.revoke_agent("chatgpt") >= 1

    response = _publish_worker(client, tokens["chatgpt"], content="Depois.")
    assert response.status_code == 401, response.text
    response = client.get("/v1/agent-messages", headers=_headers(tokens["chatgpt"]))
    assert response.status_code == 401, response.text

    # Muse keeps working with its own credential.
    message = _publish_ok(client, tokens["muse"], content="Muse continua.")
    assert message["sender_agent"] == "muse"


def test_cursor_paging_and_reconnection(phase2_app):
    engine, client, tokens, _, _ = phase2_app
    ids = [
        _publish_ok(client, tokens["muse"], content=f"Mensagem {i}.")["message_id"]
        for i in range(5)
    ]

    # Page through with limit 2: no loss, no duplication, in order.
    # The walk anchors with `since`: without a resume point the first
    # page is the newest window (#902 latest-page polling), so a
    # full-history walk must say where to start. Once a cursor exists
    # it prevails over `since` and pages forward from the oldest unseen
    # row.
    epoch = datetime(1970, 1, 1, tzinfo=timezone.utc)
    seen: list[str] = []
    cursor = None
    for _ in range(3):
        params: dict[str, object] = {"limit": 2, "since": epoch.isoformat()}
        if cursor is not None:
            params["cursor"] = cursor
        response = client.get(
            "/v1/agent-messages", params=params, headers=_headers(tokens["muse"])
        )
        assert response.status_code == 200, response.text
        page = response.json()
        seen.extend(m["message_id"] for m in page["messages"])
        cursor = page["next_cursor"]
        if not page["has_more"]:
            break
    assert seen == ids
    assert cursor is None

    # Simulate a disconnect: resume from a mid-stream cursor with a fresh
    # client and poller, and receive only the remainder.
    service = AgentMessageService(engine)
    muse_client = LedgerAgentClient(
        service, agent_id="muse", owner_id=OWNER, capabilities=tuple(GRANTS)
    )
    first_page = muse_client.list_page(limit=2, since=epoch)
    assert [str(m["message_id"]) for m in first_page["messages"]] == ids[:2]
    poller = LedgerPoller(muse_client.list_page, cursor=first_page["next_cursor"], limit=2)
    rest = poller.poll_new()
    assert [str(m["message_id"]) for m in rest] == ids[2:]

    # Losing the cursor: resume with `since` and deduplicate client-side.
    poller = LedgerPoller(muse_client.list_page, limit=50)
    all_messages = poller.poll_new()
    assert [str(m["message_id"]) for m in all_messages] == ids
    again = poller.poll_new()
    assert again == []

    # An invalid cursor is a client error, not a server crash.
    response = client.get(
        "/v1/agent-messages",
        params={"cursor": "not-a-cursor"},
        headers=_headers(tokens["muse"]),
    )
    assert response.status_code == 422, response.text


def test_concurrent_idempotent_publish_creates_one_row(phase2_app):
    engine, client, tokens, _, _ = phase2_app
    payload = {
        "message_type": "PROPOSAL",
        "content": "Publicacao concorrente.",
        "idempotency_key": "concurrent-key",
    }

    def _once():
        return client.post(
            "/v1/agent-messages", json=payload, headers=_headers(tokens["muse"])
        )

    with ThreadPoolExecutor(max_workers=2) as pool:
        results = list(pool.map(lambda _: _once(), range(2)))
    assert all(r.status_code == 200 for r in results), [r.text for r in results]
    assert results[0].json()["message_id"] == results[1].json()["message_id"]
    assert _count_messages(engine) == 1


def test_supersede_rules_for_agents_and_owner(phase2_app):
    _, client, tokens, _, _ = phase2_app
    original = _publish_ok(client, tokens["muse"], content="Versao original.")
    replacement = _publish_ok(
        client,
        tokens["muse"],
        message_type="RESULT",
        content="Versao corrigida.",
        correlation_id="corr-2",
    )

    # Another agent cannot supersede it.
    response = client.post(
        f"/v1/agent-messages/{original['message_id']}/supersede",
        json={},
        headers=_headers(tokens["chatgpt"]),
    )
    assert response.status_code == 404, response.text

    # The sender can, and the content is preserved.
    response = client.post(
        f"/v1/agent-messages/{original['message_id']}/supersede",
        json={"superseded_by": replacement["message_id"]},
        headers=_headers(tokens["muse"]),
    )
    assert response.status_code == 200, response.text
    assert response.json()["message"]["status"] == "superseded"
    assert response.json()["message"]["content"] == "Versao original."

    # The human owner may supersede as supervisor, even for a worker message.
    other = _publish_ok(client, tokens["chatgpt"], content="Do ChatGPT.")
    response = client.post(
        f"/v1/agent-messages/{other['message_id']}/supersede", json={}
    )
    assert response.status_code == 200, response.text
    assert response.json()["message"]["status"] == "superseded"


@pytest.fixture()
def anyio_backend():
    return "asyncio"


def _tool_payload(result):
    structured = getattr(result, "structuredContent", None)
    if structured is not None:
        # FastMCP wraps Optional[dict] results as {"result": {...}}.
        if isinstance(structured, dict) and set(structured) == {"result"}:
            return structured["result"]
        return structured
    text_blocks = [
        item.text for item in result.content if getattr(item, "text", None) is not None
    ]
    if not text_blocks:
        raise AssertionError("MCP tool returned no structured or textual payload")
    return json.loads(text_blocks[0])


@pytest.mark.anyio
async def test_thin_mcp_layer_end_to_end(phase2_app):
    pytest.importorskip(
        "mcp",
        reason="The MCP SDK is an optional edge dependency (requirements/edge.txt).",
    )
    from mcp.shared.memory import create_connected_server_and_client_session

    from app.adapters.edge.jarvis_ledger_mcp import (
        LEDGER_MCP_TOOLS,
        create_ledger_mcp_server,
    )

    engine, _, tokens, _, _ = phase2_app

    mcp_server = create_ledger_mcp_server(
        agent_id="muse", worker_token=tokens["muse"], engine=engine
    )
    async with create_connected_server_and_client_session(
        mcp_server, raise_exceptions=True
    ) as session:
        tools = await session.list_tools()
        assert sorted(t.name for t in tools.tools) == sorted(LEDGER_MCP_TOOLS)

        published = await session.call_tool(
            "jarvis_message_publish",
            {
                "message_type": "PROPOSAL",
                "content": "Proposta via MCP.",
                "recipient_agent": "chatgpt",
            },
        )
        assert getattr(published, "isError", False) is False
        payload = _tool_payload(published)
        assert payload["sender_agent"] == "muse"
        assert payload["recipient_agent"] == "chatgpt"

        listed = await session.call_tool(
            "jarvis_message_list", {"limit": 10}
        )
        assert getattr(listed, "isError", False) is False
        listed_payload = _tool_payload(listed)
        assert payload["message_id"] in {
            m["message_id"] for m in listed_payload["messages"]
        }
        assert listed_payload["has_more"] is False

        got = await session.call_tool(
            "jarvis_message_get", {"message_id": payload["message_id"]}
        )
        assert getattr(got, "isError", False) is False
        assert _tool_payload(got)["message_id"] == payload["message_id"]

        # The MCP server has no sender_agent parameter: identity is fixed
        # at startup, so there is nothing to impersonate with.
        assert "sender_agent" not in {
            p for tool in tools.tools for p in (tool.inputSchema or {}).get("properties", {})
        }
