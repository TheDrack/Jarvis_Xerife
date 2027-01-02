"""E2E HTTP against the REAL Postgres task queue (ADR-008, item 1).

Same shape as tests/multiagent/test_http_e2e.py — real FastAPI app (only the
agent-tasks router) served by a real uvicorn server on loopback, real
PriorityQueueMiniAgent over real HTTP, fake text_reasoning handler — but with
the REAL AgentTaskQueueService over a SQLAlchemy engine pointed at a local
PostgreSQL 16 database with the real queue migrations applied. No in-memory
fake queue: enqueue/heartbeat go through the service's direct SQL and
claim/renew/finish/release go through the real RPCs
(claim_next_jarvis_agent_task, recover_expired_jarvis_agent_tasks,
finish_jarvis_agent_task, renew_jarvis_agent_task_lease,
release_jarvis_agent_task).

How to run locally
------------------
1. Install PostgreSQL 16 (Debian/Ubuntu)::

       sudo apt-get install -y postgresql-16
       sudo pg_ctlcluster 16 main start   # if the cluster is not online

2. Create the test database, the Supabase-style roles the migrations
   grant/revoke for, and a login role that is a member of service_role
   (the RPCs only grant EXECUTE to service_role, and the tables have RLS
   enabled, so the test role must own the objects / bypass RLS the way
   service_role does on Supabase — applying the migrations as this role
   makes it the owner)::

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

3. Apply the queue migrations, in this order, as jarvis_test::

       export PGPASSWORD=jarvis_test_local
       for f in \
         supabase/migrations/20261024142635_202610230002_multi_agent_control_plane.sql \
         supabase/migrations/20261024142639_202610230004_priority_routine_scheduler.sql \
         supabase/migrations/20261027165940_20261027_multi_agent_model_provider_heartbeat.sql \
         supabase/migrations/20261105023946_provider_aware_remote_task_claims.sql \
         supabase/migrations/20261105202000_direct_claim_parent_dependency_guard.sql \
         supabase/migrations/20261107020000_task_lease_renewal_null_duration_guard.sql \
         supabase/migrations/20261107025840_release_failed_task_attempt.sql \
         supabase/migrations/20261108120000_agent_task_ownership.sql ; do \
         psql -h 127.0.0.1 -U jarvis_test -d jarvis_test -v ON_ERROR_STOP=1 -q -f "$f"; \
       done

4. Run this module with the venv, pointing at the local database::

       JARVIS_TASK_QUEUE_E2E_POSTGRES_URL='postgresql+psycopg2://jarvis_test:jarvis_test_local@127.0.0.1:5432/jarvis_test' \
         /home/hatch/.venvs/jx-full/bin/python -m pytest \
         tests/multiagent/test_http_e2e_postgres.py -q -p no:cacheprovider --no-cov

   Without JARVIS_TASK_QUEUE_E2E_POSTGRES_URL every test in this module
   skips: CI has no Postgres and must not fail because of that. The URL is
   read from the environment (never hard-coded) and is also used, verbatim,
   as JARVIS_TASK_QUEUE_DATABASE_URL for the app under test, so the router
   builds its engine exactly like production does.

Tables are truncated (CASCADE) before and after each test so tests never
see each other's tasks, agents, attempts, or events.
"""
from __future__ import annotations

import gc
import os
import socket
import threading
import time
from types import SimpleNamespace

import httpx
import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient
from sqlalchemy import create_engine, text

from app.adapters.infrastructure.routers.agent_tasks import create_agent_tasks_router
from app.application.services.agent_task_queue_service import AgentTaskQueueService
from app.multiagent.priority_queue_mini_agent import PriorityQueueMiniAgent

WORKER = SimpleNamespace(
    agent_id="mini-1",
    principal_id="worker:mini-1",
    available_tools=("text_reasoning",),
    model_provider="groq",
)
HEADERS = {"X-Jarvis-Worker-Token": "worker-test-token"}

E2E_URL_ENV = "JARVIS_TASK_QUEUE_E2E_POSTGRES_URL"

REQUIRED_FUNCTIONS = (
    "claim_next_jarvis_agent_task",
    "recover_expired_jarvis_agent_tasks",
    "finish_jarvis_agent_task",
    "renew_jarvis_agent_task_lease",
    "release_jarvis_agent_task",
)

TABLES_TO_TRUNCATE = (
    "jarvis_agent_tasks",
    "jarvis_agents",
    "jarvis_agent_attempts",
    "jarvis_agent_events",
    "jarvis_routine_definitions",
)


def _normalize_pg_url(url: str) -> str:
    """Force the psycopg2 driver: SQLAlchemy's bare postgresql:// picks psycopg 3."""
    if url.startswith("postgres://"):
        return "postgresql+psycopg2://" + url[len("postgres://"):]
    if url.startswith("postgresql://"):
        return "postgresql+psycopg2://" + url[len("postgresql://"):]
    return url


def _truncate(engine) -> None:
    tables = ", ".join(f"public.{name}" for name in TABLES_TO_TRUNCATE)
    with engine.begin() as conn:
        conn.execute(text(f"TRUNCATE {tables} CASCADE"))


def _db_task(engine, task_id: str) -> dict | None:
    with engine.connect() as conn:
        row = conn.execute(
            text("select * from public.jarvis_agent_tasks where task_id = :task_id"),
            {"task_id": task_id},
        ).mappings().first()
    return dict(row) if row else None


def _db_agent(engine, agent_id: str) -> dict | None:
    with engine.connect() as conn:
        row = conn.execute(
            text("select * from public.jarvis_agents where agent_id = :agent_id"),
            {"agent_id": agent_id},
        ).mappings().first()
    return dict(row) if row else None


def _db_attempts(engine, task_id: str) -> list[dict]:
    with engine.connect() as conn:
        rows = conn.execute(
            text(
                "select attempt_id, status, agent_id from public.jarvis_agent_attempts "
                "where task_id = :task_id order by started_at asc, attempt_id asc"
            ),
            {"task_id": task_id},
        ).mappings().all()
    return [dict(row) for row in rows]


def _db_event_types(engine, task_id: str) -> list[str]:
    with engine.connect() as conn:
        rows = conn.execute(
            text(
                "select event_type from public.jarvis_agent_events "
                "where task_id = :task_id order by event_id asc"
            ),
            {"task_id": task_id},
        ).mappings().all()
    return [str(row["event_type"]) for row in rows]


class FakeHandler:
    def __init__(self, result=None, error=None):
        self.result = result or {"success": True, "output": "resumo fake", "engine": "fake"}
        self.error = error
        self.messages = []

    def __call__(self, message):
        self.messages.append(message)
        if self.error:
            raise self.error
        return self.result


@pytest.fixture()
def pg_queue_app(monkeypatch):
    pg_url = os.environ.get(E2E_URL_ENV, "").strip()
    if not pg_url:
        pytest.skip(
            f"{E2E_URL_ENV} is not set; this module needs a local PostgreSQL "
            "with the Jarvis task-queue migrations applied (see the module "
            "docstring). CI has no Postgres and must not fail here."
        )
    engine = create_engine(_normalize_pg_url(pg_url), pool_pre_ping=True)
    try:
        with engine.connect() as conn:
            conn.execute(text("select 1")).scalar_one()
            missing = [
                name
                for name in REQUIRED_FUNCTIONS
                if conn.execute(
                    text(
                        "select count(*) from pg_proc "
                        "where proname = :name and pronamespace = 'public'::regnamespace"
                    ),
                    {"name": name},
                ).scalar_one()
                == 0
            ]
    except Exception as exc:
        engine.dispose()
        pytest.fail(f"Postgres E2E database at {E2E_URL_ENV} is not usable: {exc!r}")
    if missing:
        engine.dispose()
        pytest.fail(
            "Postgres E2E database is missing the queue RPCs (apply the "
            f"migrations first): {', '.join(missing)}"
        )
    _truncate(engine)

    # The app under test builds its engine from this env var, exactly like
    # production (see create_agent_tasks_router.queue_engine). Pass the URL
    # verbatim so the router's own postgres:// rewrite is exercised too.
    monkeypatch.setenv("JARVIS_TASK_QUEUE_DATABASE_URL", pg_url)
    # The adapter engine is a fallback only; the env var above wins.
    adapter = SimpleNamespace(engine=engine)
    app = FastAPI()
    app.include_router(
        create_agent_tasks_router(
            adapter,
            lambda: SimpleNamespace(user_id="owner-1"),
            get_current_worker=lambda: WORKER,
        )
    )

    # Serve the real app on loopback so the sync worker uses real HTTP.
    import uvicorn

    # Guard against a mocked uvicorn: tests/test_main.py used to replace
    # sys.modules['uvicorn'] with a MagicMock at import time, which made
    # this fixture silently start a mock server that never listens and
    # every worker request fail with "Connection refused" in the full
    # suite (while passing in isolation). Fail loudly instead.
    if not (hasattr(uvicorn, "Config") and hasattr(uvicorn, "Server")):
        pytest.fail("real uvicorn is not importable in this session")
    if uvicorn.Config.__module__.startswith("unittest.mock"):
        pytest.fail("uvicorn was replaced by a mock in this session")

    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        port = sock.getsockname()[1]
    config = uvicorn.Config(app, host="127.0.0.1", port=port, log_level="error")
    server = uvicorn.Server(config)
    thread = threading.Thread(target=server.run, daemon=True)
    thread.start()
    base_url = f"http://127.0.0.1:{port}"
    deadline = time.monotonic() + 10
    started = False
    while time.monotonic() < deadline:
        if getattr(server, "started", False):
            try:
                with httpx.Client(timeout=1.0, trust_env=False) as probe:
                    probe.post(f"{base_url}/v1/agent-tasks/claim-next", json={"agent_id": "mini-1"})
                started = True
                break
            except Exception:
                pass
        if not thread.is_alive():
            break
        time.sleep(0.05)
    if not started:
        server.should_exit = True
        thread.join(timeout=5)
        engine.dispose()
        pytest.fail(
            "uvicorn test server did not become ready within 10s "
            f"(thread alive: {thread.is_alive()}, server.started: "
            f"{getattr(server, 'started', None)})"
        )
    yield engine, app, base_url
    server.should_exit = True
    thread.join(timeout=5)
    _truncate(engine)
    engine.dispose()
    # The router builds its own engine from the env URL (lru_cached per
    # router); drop it with the app so no pooled connections linger.
    gc.collect()


def _worker(base_url, handler, lease_seconds=90):
    # trust_env=False: httpx 0.29 fails to parse NO_PROXY entries such as
    # "[::1]" in this environment; the worker talks to loopback directly
    # and must not go through an egress proxy anyway.
    http_client = httpx.Client(base_url=base_url, timeout=15.0, trust_env=False)
    return PriorityQueueMiniAgent(
        api_base_url=base_url,
        worker_token="worker-test-token",
        agent_id="mini-1",
        handler=handler,
        lease_seconds=lease_seconds,
        client=http_client,
    ), http_client


def _enqueue(client, task_id, objective, **extra):
    payload = {
        "task_id": task_id,
        "objective": objective,
        "required_tools": ["text_reasoning"],
    }
    payload.update(extra)
    response = client.post("/v1/agent-tasks", json=payload)
    assert response.status_code == 200, response.text
    return response.json()


def test_postgres_e2e_claimed_to_completed(pg_queue_app):
    engine, app, base_url = pg_queue_app
    client = TestClient(app)
    _enqueue(client, "task-pg-1", "Resuma o texto fornecido.")

    handler = FakeHandler()
    worker, http_client = _worker(base_url, handler)
    try:
        result = worker.run_once()
    finally:
        http_client.close()

    assert result["status"] == "completed"
    assert result["task_id"] == "task-pg-1"
    assert handler.messages[0].payload["objective"] == "Resuma o texto fornecido."

    # The real RPCs, not the fake: row state, attempt row and event row.
    task = _db_task(engine, "task-pg-1")
    assert task is not None
    assert task["status"] == "completed"
    assert task["attempts"] == 1
    assert task["result"]["output"] == "resumo fake"
    assert task["attempt_id"] is not None
    agent = _db_agent(engine, "mini-1")
    assert agent is not None
    assert agent["active_tasks"] == 0
    assert agent["status"] == "available"
    assert "text_reasoning" in list(agent["available_tools"] or [])
    attempts = _db_attempts(engine, "task-pg-1")
    assert [a["status"] for a in attempts] == ["completed"]
    assert "task.completed" in _db_event_types(engine, "task-pg-1")


def test_postgres_e2e_empty_queue_returns_none(pg_queue_app):
    engine, app, base_url = pg_queue_app
    handler = FakeHandler()
    worker, http_client = _worker(base_url, handler)
    try:
        assert worker.run_once() is None
    finally:
        http_client.close()
    assert handler.messages == []
    # The heartbeat alone registers the agent in the real table.
    agent = _db_agent(engine, "mini-1")
    assert agent is not None
    assert agent["status"] == "available"


def test_postgres_e2e_worker_without_grant_cannot_claim(pg_queue_app):
    engine, app, base_url = pg_queue_app
    client = TestClient(app)
    _enqueue(
        client,
        "task-pg-shell",
        "Execute algo no shell.",
        required_tools=["shell_execute"],
    )
    handler = FakeHandler()
    worker, http_client = _worker(base_url, handler)
    try:
        assert worker.run_once() is None
    finally:
        http_client.close()
    assert handler.messages == []
    task = _db_task(engine, "task-pg-shell")
    assert task is not None
    assert task["status"] == "ready"
    assert task["attempts"] == 0


def test_postgres_e2e_lease_expiry_via_real_clock_and_stale_finish(pg_queue_app):
    engine, app, base_url = pg_queue_app
    client = TestClient(app)
    _enqueue(client, "task-pg-lease", "Tarefa com lease curto.")
    client.post(
        "/v1/agents/heartbeat",
        json={"agent_id": "mini-1", "available_tools": ["text_reasoning"]},
        headers=HEADERS,
    )
    first = client.post(
        "/v1/agent-tasks/claim-next",
        json={"agent_id": "mini-1", "lease_seconds": 10},
        headers=HEADERS,
    )
    assert first.status_code == 200
    first_task = first.json()["task"]
    assert first_task is not None
    stale_attempt = first_task["attempt_id"]
    assert stale_attempt is not None

    # The real claim RPC marks the agent busy while it holds the lease
    # (the in-memory fake never changes agent status).
    agent = _db_agent(engine, "mini-1")
    assert agent["status"] == "busy"
    assert agent["active_tasks"] == 1

    # Real clock: wait out the 10s lease (12s for scheduling margin).
    time.sleep(12)
    second = client.post(
        "/v1/agent-tasks/claim-next",
        json={"agent_id": "mini-1", "lease_seconds": 10},
        headers=HEADERS,
    )
    assert second.status_code == 200
    second_task = second.json()["task"]
    assert second_task is not None
    assert second_task["attempt_id"] != stale_attempt
    task = _db_task(engine, "task-pg-lease")
    assert task["status"] == "claimed"
    assert task["attempts"] == 2
    # The recovery RPC failed the expired attempt row.
    attempts = _db_attempts(engine, "task-pg-lease")
    assert [str(a["attempt_id"]) for a in attempts] == [stale_attempt, second_task["attempt_id"]]
    assert [a["status"] for a in attempts] == ["failed", "claimed"]

    stale_finish = client.post(
        "/v1/agent-tasks/task-pg-lease/finish",
        json={"agent_id": "mini-1", "attempt_id": stale_attempt, "status": "completed", "result": {}},
        headers=HEADERS,
    )
    assert stale_finish.status_code == 409
    assert _db_task(engine, "task-pg-lease")["status"] == "claimed"

    # The current attempt can finish normally.
    ok_finish = client.post(
        "/v1/agent-tasks/task-pg-lease/finish",
        json={
            "agent_id": "mini-1",
            "attempt_id": second_task["attempt_id"],
            "status": "completed",
            "result": {"success": True},
        },
        headers=HEADERS,
    )
    assert ok_finish.status_code == 200
    task = _db_task(engine, "task-pg-lease")
    assert task["status"] == "completed"
    assert _db_agent(engine, "mini-1")["active_tasks"] == 0


def test_postgres_e2e_handler_failure_releases_task(pg_queue_app):
    engine, app, base_url = pg_queue_app
    client = TestClient(app)
    _enqueue(client, "task-pg-fail", "Tarefa que falha no handler.")
    handler = FakeHandler(error=RuntimeError("boom"))
    worker, http_client = _worker(base_url, handler)
    try:
        with pytest.raises(RuntimeError, match="boom"):
            worker.run_once()
    finally:
        http_client.close()
    task = _db_task(engine, "task-pg-fail")
    assert task["status"] == "ready"
    assert task["attempts"] == 1
    assert _db_agent(engine, "mini-1")["active_tasks"] == 0
    attempts = _db_attempts(engine, "task-pg-fail")
    assert [a["status"] for a in attempts] == ["failed"]
    assert "task.released" in _db_event_types(engine, "task-pg-fail")


def test_postgres_e2e_renew_lease(pg_queue_app):
    engine, app, base_url = pg_queue_app
    client = TestClient(app)
    _enqueue(client, "task-pg-renew", "Tarefa com renovacao de lease.")
    client.post(
        "/v1/agents/heartbeat",
        json={"agent_id": "mini-1", "available_tools": ["text_reasoning"]},
        headers=HEADERS,
    )
    claimed = client.post(
        "/v1/agent-tasks/claim-next",
        json={"agent_id": "mini-1", "lease_seconds": 10},
        headers=HEADERS,
    )
    assert claimed.status_code == 200
    claimed_task = claimed.json()["task"]
    assert claimed_task is not None
    attempt_id = claimed_task["attempt_id"]
    before = _db_task(engine, "task-pg-renew")["lease_expires_at"]

    renewed = client.post(
        "/v1/agent-tasks/task-pg-renew/renew",
        json={"agent_id": "mini-1", "attempt_id": attempt_id, "lease_seconds": 60},
        headers=HEADERS,
    )
    assert renewed.status_code == 200, renewed.text
    assert renewed.json()["renewed"] is True
    after = _db_task(engine, "task-pg-renew")["lease_expires_at"]
    assert after > before
    assert "task.lease_renewed" in _db_event_types(engine, "task-pg-renew")

    # A foreign/stale attempt cannot renew.
    stale_renew = client.post(
        "/v1/agent-tasks/task-pg-renew/renew",
        json={
            "agent_id": "mini-1",
            "attempt_id": "00000000-0000-0000-0000-000000000000",
            "lease_seconds": 60,
        },
        headers=HEADERS,
    )
    assert stale_renew.status_code == 409

    ok_finish = client.post(
        "/v1/agent-tasks/task-pg-renew/finish",
        json={
            "agent_id": "mini-1",
            "attempt_id": attempt_id,
            "status": "completed",
            "result": {"success": True},
        },
        headers=HEADERS,
    )
    assert ok_finish.status_code == 200
    assert _db_task(engine, "task-pg-renew")["status"] == "completed"
