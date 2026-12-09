"""E2E HTTP for GitHub webhook -> message ledger (ADR-011, Fase 3).

Real FastAPI app (only the webhook router) via TestClient, real
AgentMessageService over a SQLAlchemy engine pointed at a local
PostgreSQL 16 database with the ledger migration applied. No fake
ledger: a signed delivery must create exactly one row in
public.jarvis_agent_message_ledger, and a redelivery must not create
a second one (durable dedup via the idempotency key).

How to run locally: same setup as
tests/multiagent/test_agent_messages_e2e_postgres.py — PostgreSQL 16,
database ``jarvis_test`` with the queue, credential and ledger
migrations applied, then::

JARVIS_TASK_QUEUE_E2E_POSTGRES_URL=<redacted>
         /home/hatch/.venvs/jx-full/bin/python -m pytest \\
         tests/multiagent/test_github_webhook_ledger_e2e_postgres.py -q -p no:cacheprovider --no-cov

Without JARVIS_TASK_QUEUE_E2E_POSTGRES_URL every test in this module
skips: CI has no Postgres and must not fail because of that.
"""
from __future__ import annotations

import hashlib
import hmac
import json
import os

import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient
from sqlalchemy import create_engine, text

from app.adapters.infrastructure.routers.github_webhook import (
    create_github_webhook_router,
)

E2E_URL_ENV = "JARVIS_TASK_QUEUE_E2E_POSTGRES_URL"
SECRET = "test-webhook-secret"
OWNER = "owner-e2e-webhook"


def _normalize_pg_url(url: str) -> str:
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


def _all_messages(engine) -> list[dict]:
    with engine.connect() as conn:
        return [
            dict(row)
            for row in conn.execute(
                text("select * from public.jarvis_agent_message_ledger")
            ).mappings()
        ]


def _pr_comment_payload(body="Comentário real na PR."):
    return {
        "action": "created",
        "comment": {
            "id": 777,
            "body": body,
            "html_url": "https://github.com/TheDrack/Jarvis_Xerife/pull/903#issuecomment-777",
            "user": {"login": "TheDrack", "type": "User"},
        },
        "issue": {
            "number": 903,
            "pull_request": {"url": "https://api.github.com/repos/TheDrack/Jarvis_Xerife/pulls/903"},
        },
        "repository": {"full_name": "TheDrack/Jarvis_Xerife"},
    }


def _signed_headers(body: bytes, event: str, delivery: str) -> dict[str, str]:
    signature = hmac.new(SECRET.encode(), body, hashlib.sha256).hexdigest()
    return {
        "X-Hub-Signature-256": f"sha256={signature}",
        "X-GitHub-Event": event,
        "X-GitHub-Delivery": delivery,
        "Content-Type": "application/json",
    }


@pytest.fixture()
def webhook_app(monkeypatch):
    pg_url = os.environ.get(E2E_URL_ENV, "").strip()
    if not pg_url:
        pytest.skip(
            f"{E2E_URL_ENV} is not set; this module needs a local PostgreSQL "
            "with the Jarvis message-ledger migration applied (see the module "
            "docstring). CI has no Postgres and must not fail here."
        )
    engine = create_engine(_normalize_pg_url(pg_url), pool_pre_ping=True)
    try:
        with engine.connect() as conn:
            conn.execute(text("select 1")).scalar_one()
            table = conn.execute(
                text(
                    "select count(*) from information_schema.tables "
                    "where table_schema = 'public' "
                    "and table_name = 'jarvis_agent_message_ledger'"
                )
            ).scalar_one()
    except Exception as exc:
        engine.dispose()
        pytest.fail(f"Postgres E2E database at {E2E_URL_ENV} is not usable: {exc!r}")
    if table != 1:
        engine.dispose()
        pytest.fail("Postgres E2E database is missing jarvis_agent_message_ledger")
    _truncate(engine)
    monkeypatch.setenv("GITHUB_WEBHOOK_SECRET", SECRET)
    monkeypatch.setenv("JARVIS_TASK_QUEUE_DATABASE_URL", pg_url)
    monkeypatch.setenv("JARVIS_LEDGER_WORKER_OWNER_ID", OWNER)
    app = FastAPI()
    app.include_router(create_github_webhook_router())
    client = TestClient(app)
    yield engine, client
    _truncate(engine)
    engine.dispose()


def test_signed_pr_comment_publishes_one_ledger_row(webhook_app):
    engine, client = webhook_app
    body = json.dumps(_pr_comment_payload()).encode()
    response = client.post(
        "/v1/github/webhook",
        content=body,
        headers=_signed_headers(body, "issue_comment", "e2e-delivery-1"),
    )
    assert response.status_code == 200, response.text
    assert response.json()["ledger"] == "published"
    assert _count_messages(engine) == 1
    row = _all_messages(engine)[0]
    assert row["sender_agent"] == "github:TheDrack"
    assert row["message_type"] == "REVIEW"
    assert row["recipient_agent"] is None
    assert row["owner_id"] == OWNER
    assert row["created_by"] == "github-webhook"
    assert row["correlation_id"] == "github:pr:TheDrack/Jarvis_Xerife#903"
    assert row["idempotency_key"] == "github-webhook:e2e-delivery-1"
    assert "Comentário real na PR." in row["content"]
    assert row["evidence"]["comment_url"].endswith("#issuecomment-777")


def test_redelivery_is_durable_duplicate_without_second_row(webhook_app):
    engine, client = webhook_app
    body = json.dumps(_pr_comment_payload()).encode()
    headers = _signed_headers(body, "issue_comment", "e2e-delivery-2")
    first = client.post("/v1/github/webhook", content=body, headers=headers)
    assert first.status_code == 200, first.text
    first_id = first.json()["message_id"]
    # Simulate a process restart: a fresh router has an empty in-memory
    # seen-delivery set, so only the ledger idempotency key can dedup.
    fresh_app = FastAPI()
    fresh_app.include_router(create_github_webhook_router())
    second = TestClient(fresh_app).post(
        "/v1/github/webhook", content=body, headers=headers
    )
    assert second.status_code == 200, second.text
    assert second.json()["ledger"] == "published"
    assert second.json()["message_id"] == first_id
    assert _count_messages(engine) == 1


def test_invalid_signature_publishes_nothing(webhook_app):
    engine, client = webhook_app
    body = json.dumps(_pr_comment_payload()).encode()
    headers = _signed_headers(body, "issue_comment", "e2e-delivery-3")
    headers["X-Hub-Signature-256"] = "sha256=" + "0" * 64
    response = client.post("/v1/github/webhook", content=body, headers=headers)
    assert response.status_code == 401
    assert _count_messages(engine) == 0


def test_irrelevant_event_is_ignored_without_row(webhook_app):
    engine, client = webhook_app
    body = json.dumps({"action": "opened", "pull_request": {"number": 903}}).encode()
    response = client.post(
        "/v1/github/webhook",
        content=body,
        headers=_signed_headers(body, "pull_request", "e2e-delivery-4"),
    )
    assert response.status_code == 200, response.text
    assert response.json()["ledger"] == "ignored"
    assert _count_messages(engine) == 0


def test_mappable_event_without_ledger_config_is_503(monkeypatch):
    monkeypatch.setenv("GITHUB_WEBHOOK_SECRET", SECRET)
    monkeypatch.delenv("JARVIS_TASK_QUEUE_DATABASE_URL", raising=False)
    monkeypatch.delenv("DATABASE_URL", raising=False)
    monkeypatch.delenv("JARVIS_LEDGER_WORKER_OWNER_ID", raising=False)
    app = FastAPI()
    app.include_router(create_github_webhook_router())
    body = json.dumps(_pr_comment_payload()).encode()
    response = TestClient(app).post(
        "/v1/github/webhook",
        content=body,
        headers=_signed_headers(body, "issue_comment", "e2e-delivery-5"),
    )
    assert response.status_code == 503
