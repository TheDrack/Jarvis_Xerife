"""E2E HTTP for the inter-agent message ledger (ADR-009, Fase 1).

Real FastAPI app (only the agent-messages router) via TestClient, real
AgentMessageService over a SQLAlchemy engine pointed at a local
PostgreSQL 16 database with the ledger migration applied. No in-memory
fake: publish/list/get/supersede go through the real SQL in
AgentMessageService against the real jarvis_agent_message_ledger table.

How to run locally
------------------
1. Install PostgreSQL 16 (Debian/Ubuntu)::

       sudo apt-get install -y postgresql-16
       sudo pg_ctlcluster 16 main start   # if the cluster is not online

2. Create the test database and roles (same setup as
   tests/multiagent/test_http_e2e_postgres.py)::

       sudo -u postgres psql -v ON_ERROR_STOP=1 <<'SQL'
       CREATE ROLE anon NOLOGIN;
       CREATE ROLE authenticated NOLOGIN;
       -- BYPASSRLS mirrors Supabase: the production service_role bypasses
       -- RLS by design, so the column grants + trigger govern it. Without
       -- it, RLS default-deny silently blocks the service_role supersede
       -- transition on the ledger (0 rows affected) and the immutability
       -- E2E test fails.
       CREATE ROLE service_role NOLOGIN BYPASSRLS;
       CREATE ROLE jarvis_test LOGIN PASSWORD 'jarvis_test_local' IN ROLE service_role;
       CREATE DATABASE jarvis_test OWNER jarvis_test;
       SQL

   The password above is a throwaway credential for the LOCAL test
   database only. Never reuse a production password here.

3. Apply the ledger migrations, as jarvis_test::

       export PGPASSWORD=jarvis_test_local
       psql -h 127.0.0.1 -U jarvis_test -d jarvis_test -v ON_ERROR_STOP=1 -q \
         -f supabase/migrations/20261208130000_agent_message_ledger.sql
       psql -h 127.0.0.1 -U jarvis_test -d jarvis_test -v ON_ERROR_STOP=1 -q \
         -f supabase/migrations/20261208190000_agent_message_ledger_integrity.sql

4. Run this module with the venv, pointing at the local database::

       JARVIS_TASK_QUEUE_E2E_POSTGRES_URL='postgresql+psycopg2://jarvis_test:jarvis_test_local@127.0.0.1:5432/jarvis_test' \
         /home/hatch/.venvs/jx-full/bin/python -m pytest \
         tests/multiagent/test_agent_messages_e2e_postgres.py -q -p no:cacheprovider --no-cov

   Without JARVIS_TASK_QUEUE_E2E_POSTGRES_URL every test in this module
   skips: CI has no Postgres and must not fail because of that. The URL is
   read from the environment (never hard-coded) and is also used, verbatim,
   as JARVIS_TASK_QUEUE_DATABASE_URL for the app under test, so the router
   builds its engine exactly like production does.

The ledger table is truncated before and after each test so tests never
see each other's messages. The queue tables are untouched.
"""
from __future__ import annotations

import os
from datetime import datetime, timedelta, timezone
from types import SimpleNamespace

import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient
from sqlalchemy import create_engine, text

from app.adapters.infrastructure.routers.agent_messages import (
    create_agent_messages_router,
)

E2E_URL_ENV = "JARVIS_TASK_QUEUE_E2E_POSTGRES_URL"


def _normalize_pg_url(url: str) -> str:
    """Force the psycopg2 driver: SQLAlchemy's bare postgresql:// picks psycopg 3."""
    if url.startswith("postgres://"):
        return "postgresql+psycopg2://" + url[len("postgres://"):]
    if url.startswith("postgresql://"):
        return "postgresql+psycopg2://" + url[len("postgresql://"):]
    return url


def _truncate(engine) -> None:
    with engine.begin() as conn:
        conn.execute(text("TRUNCATE public.jarvis_agent_message_ledger CASCADE"))


def _count_messages(engine) -> int:
    with engine.connect() as conn:
        return conn.execute(
            text("select count(*) from public.jarvis_agent_message_ledger")
        ).scalar_one()


def _db_message(engine, message_id: str) -> dict | None:
    with engine.connect() as conn:
        row = conn.execute(
            text(
                "select * from public.jarvis_agent_message_ledger "
                "where message_id = cast(:message_id as uuid)"
            ),
            {"message_id": message_id},
        ).mappings().first()
    return dict(row) if row else None


@pytest.fixture()
def ledger_app(monkeypatch):
    pg_url = os.environ.get(E2E_URL_ENV, "").strip()
    if not pg_url:
        pytest.skip(
            f"{E2E_URL_ENV} is not set; this module needs a local PostgreSQL "
            "with the Jarvis message-ledger migration applied (see the module "
            "docstring). CI jobs without the dedicated disposable PostgreSQL service skip these tests."
        )
    engine = create_engine(_normalize_pg_url(pg_url), pool_pre_ping=True)
    try:
        with engine.connect() as conn:
            conn.execute(text("select 1")).scalar_one()
            table_exists = (
                conn.execute(
                    text(
                        "select count(*) from information_schema.tables "
                        "where table_schema = 'public' "
                        "and table_name = 'jarvis_agent_message_ledger'"
                    )
                ).scalar_one()
                > 0
            )
    except Exception as exc:
        engine.dispose()
        pytest.fail(f"Postgres E2E database at {E2E_URL_ENV} is not usable: {exc!r}")
    if not table_exists:
        engine.dispose()
        pytest.fail(
            "Postgres E2E database is missing the jarvis_agent_message_ledger "
            "table (apply supabase/migrations/20261208130000_agent_message_ledger.sql and "
            "20261208190000_agent_message_ledger_integrity.sql first)"
        )
    _truncate(engine)

    # The app under test builds its engine from this env var, exactly like
    # production (see create_agent_messages_router.ledger_engine).
    monkeypatch.setenv("JARVIS_TASK_QUEUE_DATABASE_URL", pg_url)
    adapter = SimpleNamespace(engine=engine)
    owner_holder = {"owner": "owner-1"}
    app = FastAPI()
    app.include_router(
        create_agent_messages_router(
            adapter,
            lambda: SimpleNamespace(user_id=owner_holder["owner"]),
        )
    )
    yield engine, TestClient(app), owner_holder
    _truncate(engine)
    engine.dispose()


def _publish(client, sender="owner", **extra):
    payload = {
        "sender_agent": sender,
        "message_type": "PROPOSAL",
        "content": "Proposta de ledger.",
    }
    payload.update(extra)
    response = client.post("/v1/agent-messages", json=payload)
    assert response.status_code == 200, response.text
    return response.json()


def test_ledger_e2e_publish_and_list_by_recipient(ledger_app):
    engine, client, _ = ledger_app
    direct = _publish(client, recipient_agent="chatgpt", content="Para o ChatGPT.")
    broadcast = _publish(
        client, sender="owner", message_type="QUESTION", content="Para todos."
    )
    other = _publish(client, recipient_agent="muse", content="Para o Muse.")

    assert direct["status"] == "active"
    assert direct["sender_agent"] == "owner"
    assert direct["owner_id"] == "owner-1"
    assert direct["evidence"] == {}
    assert direct["message_id"]
    assert _db_message(engine, direct["message_id"]) is not None

    # Recipient filter matches addressed messages AND broadcasts.
    response = client.get("/v1/agent-messages", params={"recipient_agent": "chatgpt"})
    assert response.status_code == 200
    seen = {m["message_id"] for m in response.json()["messages"]}
    assert seen == {direct["message_id"], broadcast["message_id"]}

    response = client.get("/v1/agent-messages")
    assert response.status_code == 200
    seen = {m["message_id"] for m in response.json()["messages"]}
    assert seen == {direct["message_id"], broadcast["message_id"], other["message_id"]}

    # Polling order is chronological.
    ordered = [m["message_id"] for m in response.json()["messages"]]
    assert ordered == [direct["message_id"], broadcast["message_id"], other["message_id"]]

    response = client.get("/v1/agent-messages", params={"since": "2999-01-01T00:00:00Z"})
    assert response.status_code == 200
    assert response.json()["messages"] == []


def test_ledger_e2e_idempotency_does_not_duplicate(ledger_app):
    engine, client, owner_holder = ledger_app
    first = _publish(
        client, content="Proposta idempotente.", idempotency_key="ledger-key-1"
    )
    second = _publish(
        client, content="Proposta idempotente.", idempotency_key="ledger-key-1"
    )
    assert second["message_id"] == first["message_id"]
    assert _count_messages(engine) == 1

    # The same key under another owner is refused, not silently reused.
    owner_holder["owner"] = "owner-2"
    response = client.post(
        "/v1/agent-messages",
        json={
            "sender_agent": "owner",
            "message_type": "PROPOSAL",
            "content": "Proposta idempotente.",
            "idempotency_key": "ledger-key-1",
        },
    )
    assert response.status_code == 403, response.text
    assert _count_messages(engine) == 1


def test_ledger_e2e_invalid_message_type_is_rejected(ledger_app):
    _, client, _ = ledger_app
    response = client.post(
        "/v1/agent-messages",
        json={"sender_agent": "owner", "message_type": "RUMOR", "content": "Boato."},
    )
    assert response.status_code == 422, response.text


def test_ledger_e2e_supersede_preserves_content(ledger_app):
    engine, client, _ = ledger_app
    original = _publish(
        client, content="Versao original.", correlation_id="corr-supersede"
    )
    replacement = _publish(
        client,
        message_type="RESULT",
        content="Versao corrigida.",
        correlation_id="corr-supersede",
    )

    response = client.post(
        f"/v1/agent-messages/{original['message_id']}/supersede",
        json={"superseded_by": replacement["message_id"]},
    )
    assert response.status_code == 200, response.text
    assert response.json()["superseded"] is True
    superseded = response.json()["message"]
    assert superseded["status"] == "superseded"
    assert superseded["content"] == "Versao original."
    assert superseded["superseded_by"] == replacement["message_id"]
    assert superseded["superseded_at"] is not None

    # The database row keeps the original content.
    row = _db_message(engine, original["message_id"])
    assert row is not None
    assert row["content"] == "Versao original."
    assert row["status"] == "superseded"

    # A second supersede is refused: the message is already superseded.
    again = client.post(
        f"/v1/agent-messages/{original['message_id']}/supersede", json={}
    )
    assert again.status_code == 404, again.text

    # The replacement itself is still active.
    got = client.get(f"/v1/agent-messages/{replacement['message_id']}")
    assert got.status_code == 200
    assert got.json()["status"] == "active"


def test_ledger_e2e_other_owner_cannot_see_or_supersede(ledger_app):
    _, client, owner_holder = ledger_app
    message = _publish(client, content="Mensagem do owner-1.")

    owner_holder["owner"] = "owner-2"
    response = client.get("/v1/agent-messages")
    assert response.status_code == 200
    assert response.json()["messages"] == []

    got = client.get(f"/v1/agent-messages/{message['message_id']}")
    assert got.status_code == 404

    supersede = client.post(
        f"/v1/agent-messages/{message['message_id']}/supersede", json={}
    )
    assert supersede.status_code == 404

    owner_holder["owner"] = "owner-1"
    got = client.get(f"/v1/agent-messages/{message['message_id']}")
    assert got.status_code == 200
    assert got.json()["status"] == "active"


def test_ledger_e2e_list_by_correlation_id(ledger_app):
    _, client, _ = ledger_app
    first = _publish(client, content="Primeira.", correlation_id="corr-42")
    second = _publish(
        client,
        sender="owner",
        message_type="RESULT",
        content="Segunda.",
        correlation_id="corr-42",
    )
    _publish(client, content="Outra thread.", correlation_id="corr-99")

    response = client.get("/v1/agent-messages", params={"correlation_id": "corr-42"})
    assert response.status_code == 200
    seen = [m["message_id"] for m in response.json()["messages"]]
    assert seen == [first["message_id"], second["message_id"]]


def test_ledger_e2e_secret_like_content_is_rejected(ledger_app):
    _, client, _ = ledger_app
    response = client.post(
        "/v1/agent-messages",
        json={
            "sender_agent": "owner",
            "message_type": "PROPOSAL",
            "content": "use a chave sk-abcdefghij1234567890abcd para testar",
        },
    )
    assert response.status_code == 422, response.text

    response = client.post(
        "/v1/agent-messages",
        json={
            "sender_agent": "owner",
            "message_type": "PROPOSAL",
            "content": "conteudo limpo",
            "evidence": {"token": "jarvisw_abcdefghij1234567890"},
        },
    )
    assert response.status_code == 422, response.text


def test_ledger_e2e_user_jwt_cannot_publish_as_agent(ledger_app):
    """ADR-010: sender_agent muse/chatgpt belong to worker principals.

    A user JWT publishes as the owner, never as an agent. Worker tokens
    are the only way to publish as muse or chatgpt (see the Fase 2 E2E).
    """
    _, client, _ = ledger_app
    for reserved in ("muse", "chatgpt"):
        response = client.post(
            "/v1/agent-messages",
            json={
                "sender_agent": reserved,
                "message_type": "PROPOSAL",
                "content": "Tentativa de impersonacao.",
            },
        )
        assert response.status_code == 403, response.text

    response = client.post(
        "/v1/agent-messages",
        json={
            "sender_agent": "owner",
            "message_type": "PROPOSAL",
            "content": "Publicacao legitima do dono.",
        },
    )
    assert response.status_code == 200, response.text
    assert response.json()["sender_agent"] == "owner"


def test_ledger_e2e_default_poll_returns_latest_page_in_chronological_order(ledger_app):
    engine, client, _ = ledger_app
    start = datetime(2026, 1, 1, tzinfo=timezone.utc)
    inserted_ids = []
    with engine.begin() as conn:
        for index in range(55):
            message_id = conn.execute(
                text(
                    "insert into public.jarvis_agent_message_ledger ("
                    "sender_agent, project, message_type, content, evidence, "
                    "created_by, owner_id, status, created_at"
                    ") values ("
                    "'muse', 'jarvis_xerife', 'PROPOSAL', :content, '{}'::jsonb, "
                    "'owner-1', 'owner-1', 'active', :created_at"
                    ") returning message_id"
                ),
                {
                    "content": f"Mensagem {index}.",
                    "created_at": start + timedelta(seconds=index),
                },
            ).scalar_one()
            inserted_ids.append(str(message_id))

    response = client.get("/v1/agent-messages")
    assert response.status_code == 200, response.text
    messages = response.json()["messages"]

    assert len(messages) == 50
    assert [item["message_id"] for item in messages] == inserted_ids[-50:]


def test_ledger_e2e_latest_page_has_more_points_past_the_newest(ledger_app):
    """The +1 probe row of the latest window is its oldest row.

    With 55 messages and limit 50, the first page must hold exactly the
    newest 50 and has_more must be true; resuming from its next_cursor
    (the newest message) finds nothing newer. A regression here returned
    the 51-row window sliced as rows[:50], i.e. messages 4..53.
    """
    engine, client, _ = ledger_app
    start = datetime(2026, 1, 1, tzinfo=timezone.utc)
    inserted_ids = []
    with engine.begin() as conn:
        for index in range(55):
            message_id = conn.execute(
                text(
                    "insert into public.jarvis_agent_message_ledger ("
                    "sender_agent, project, message_type, content, evidence, "
                    "created_by, owner_id, status, created_at"
                    ") values ("
                    "'muse', 'jarvis_xerife', 'PROPOSAL', :content, '{}'::jsonb, "
                    "'owner-1', 'owner-1', 'active', :created_at"
                    ") returning message_id"
                ),
                {
                    "content": f"Mensagem {index}.",
                    "created_at": start + timedelta(seconds=index),
                },
            ).scalar_one()
            inserted_ids.append(str(message_id))

    response = client.get("/v1/agent-messages", params={"limit": 50})
    assert response.status_code == 200, response.text
    page = response.json()
    assert [item["message_id"] for item in page["messages"]] == inserted_ids[-50:]
    assert page["has_more"] is True
    assert page["next_cursor"]

    resumed = client.get(
        "/v1/agent-messages", params={"limit": 50, "cursor": page["next_cursor"]}
    )
    assert resumed.status_code == 200, resumed.text
    resumed_page = resumed.json()
    assert resumed_page["messages"] == []
    assert resumed_page["has_more"] is False


def test_ledger_e2e_service_role_cannot_rewrite_immutable_fields(ledger_app):
    from sqlalchemy.exc import DBAPIError

    engine, client, _ = ledger_app
    message = _publish(client, content="Mensagem imutavel.")

    for statement in (
        "update public.jarvis_agent_message_ledger set content = 'alterada' "
        "where message_id = cast(:message_id as uuid)",
        "update public.jarvis_agent_message_ledger set owner_id = 'owner-2' "
        "where message_id = cast(:message_id as uuid)",
    ):
        # The table owner is still constrained by the trigger.
        with pytest.raises(DBAPIError):
            with engine.begin() as conn:
                conn.execute(text(statement), {"message_id": message["message_id"]})

        # service_role is additionally denied these columns at the privilege layer.
        with pytest.raises(DBAPIError):
            with engine.begin() as conn:
                conn.execute(text("set local role service_role"))
                conn.execute(text(statement), {"message_id": message["message_id"]})

    row = _db_message(engine, message["message_id"])
    assert row is not None
    assert row["content"] == "Mensagem imutavel."
    assert row["owner_id"] == "owner-1"

    # The service role may perform only the one-way supersede transition.
    with engine.begin() as conn:
        conn.execute(text("set local role service_role"))
        conn.execute(
            text(
                "update public.jarvis_agent_message_ledger "
                "set status = 'superseded', superseded_at = now(), updated_at = now() "
                "where message_id = cast(:message_id as uuid) "
                "and owner_id = 'owner-1' and status = 'active'"
            ),
            {"message_id": message["message_id"]},
        )
    assert _db_message(engine, message["message_id"])["status"] == "superseded"
