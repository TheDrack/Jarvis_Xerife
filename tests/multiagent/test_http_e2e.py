"""E2E HTTP for the canonical multi-agent path (ADR-008).

Real FastAPI app (only the agent-tasks router) served by a real uvicorn
server on loopback, real PriorityQueueMiniAgent over real HTTP, fake
text_reasoning handler — no LLM, no Supabase, no httpx mocks.

httpx 0.29's ASGITransport is async-only, so the in-process server (not a
mock transport) is what lets the sync worker talk to the real app.

The queue is an in-memory reimplementation of the semantics documented in
the Postgres RPCs (claim/lease/fencing). It does NOT test the SQL RPCs
themselves; those are covered only by the Supabase E2E, which skips without
a real Supabase backend.
"""
from __future__ import annotations

import socket
import threading
import time
import uuid
from datetime import datetime, timedelta, timezone
from types import SimpleNamespace

import httpx
import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient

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


class InMemoryAgentTaskQueueService:
    """In-memory queue with the same claim/lease/fencing semantics as the SQL RPCs."""

    def __init__(self):
        self._lock = threading.Lock()
        self._tasks: dict[str, dict] = {}
        self._agents: dict[str, dict] = {}
        self._idempotency: dict[tuple[str, str | None], str] = {}
        self._offset = timedelta(0)

    def now(self) -> datetime:
        return datetime.now(timezone.utc) + self._offset

    def advance_clock(self, seconds: float) -> None:
        self._offset += timedelta(seconds=seconds)

    # -- agent presence -------------------------------------------------
    def heartbeat(self, agent_id, **kwargs):
        with self._lock:
            agent = self._agents.setdefault(
                agent_id,
                {"agent_id": agent_id, "active_tasks": 0, "last_seen_at": self.now()},
            )
            agent.update(
                {
                    "status": kwargs.get("status", "available"),
                    "available_tools": list(kwargs.get("available_tools") or []),
                    "model_provider": kwargs.get("model_provider", "unknown"),
                    "concurrency_limit": kwargs.get("concurrency_limit", 1),
                    "last_seen_at": self.now(),
                }
            )
            return {
                "agent_id": agent_id,
                "status": agent["status"],
                "active_tasks": agent["active_tasks"],
                "concurrency_limit": agent["concurrency_limit"],
                "last_seen_at": agent["last_seen_at"],
            }

    # -- enqueue --------------------------------------------------------
    def enqueue(self, task_id, objective, **kwargs):
        if not task_id.strip() or not objective.strip():
            raise ValueError("task_id and objective must not be empty")
        if not 0 <= kwargs.get("priority", 50) <= 1000:
            raise ValueError("priority must be between 0 and 1000")
        if not 1 <= kwargs.get("max_attempts", 3) <= 20:
            raise ValueError("max_attempts must be between 1 and 20")
        with self._lock:
            key = kwargs.get("idempotency_key")
            owner = kwargs.get("owner_id")
            if key is not None:
                existing_id = self._idempotency.get((key, owner))
                if existing_id is not None:
                    return dict(self._tasks[existing_id])
                if any(k == key and o != owner for (k, o) in self._idempotency):
                    raise PermissionError("idempotency_key already belongs to another owner")
            task = {
                "task_id": task_id,
                "objective": objective,
                "priority": kwargs.get("priority", 50),
                "task_type": kwargs.get("task_type", "general"),
                "required_tools": list(kwargs.get("required_tools") or []),
                "constraints": list(kwargs.get("constraints") or []),
                "acceptance_criteria": list(kwargs.get("acceptance_criteria") or []),
                "risk_level": kwargs.get("risk_level", "low"),
                "leader_id": kwargs.get("leader_id", "jarvis"),
                "parent_task_id": kwargs.get("parent_task_id"),
                "max_attempts": kwargs.get("max_attempts", 3),
                "attempts": 0,
                "status": "ready",
                "assigned_agent_id": None,
                "attempt_id": None,
                "lease_expires_at": None,
                "result": None,
                "created_by": kwargs.get("created_by"),
                "owner_id": owner,
                "created_at": self.now(),
            }
            self._tasks[task_id] = task
            if key is not None:
                self._idempotency[(key, owner)] = task_id
            return dict(task)

    # -- claim / lease --------------------------------------------------
    def _recover_expired(self):
        now = self.now()
        for task in self._tasks.values():
            if task["status"] in ("claimed", "in_progress", "verifying") and task[
                "lease_expires_at"
            ] is not None and task["lease_expires_at"] <= now:
                agent = self._agents.get(task["assigned_agent_id"] or "")
                if agent is not None:
                    agent["active_tasks"] = max(0, agent["active_tasks"] - 1)
                task["status"] = "failed" if task["attempts"] >= task["max_attempts"] else "ready"
                task["assigned_agent_id"] = None
                task["attempt_id"] = None
                task["lease_expires_at"] = None

    def claim_next(self, agent_id, lease_seconds=90):
        with self._lock:
            self._recover_expired()
            agent = self._agents.get(agent_id)
            if agent is None:
                return None
            if agent["status"] not in ("available", "busy"):
                return None
            if agent["last_seen_at"] <= self.now() - timedelta(seconds=max(90, lease_seconds)):
                return None
            if agent["active_tasks"] >= agent["concurrency_limit"]:
                return None
            available = set(agent["available_tools"])
            candidates = []
            for task in self._tasks.values():
                if task["status"] != "ready":
                    continue
                if not set(task["required_tools"]).issubset(available):
                    continue
                if task["task_type"] in ("red_team", "blue_team") and agent.get(
                    "model_provider"
                ) != "venice":
                    continue
                parent = task["parent_task_id"]
                if parent is not None:
                    parent_task = self._tasks.get(parent)
                    if parent_task is None or parent_task["status"] != "completed":
                        continue
                candidates.append(task)
            if not candidates:
                return None
            candidates.sort(key=lambda t: (-t["priority"], t["created_at"], t["task_id"]))
            task = candidates[0]
            task["status"] = "claimed"
            task["assigned_agent_id"] = agent_id
            task["attempt_id"] = str(uuid.uuid4())
            task["lease_expires_at"] = self.now() + timedelta(seconds=lease_seconds)
            task["attempts"] += 1
            agent["active_tasks"] += 1
            return {
                "task_id": task["task_id"],
                "attempt_id": task["attempt_id"],
                "objective": task["objective"],
                "task_type": task["task_type"],
                "required_tools": list(task["required_tools"]),
                "constraints": list(task["constraints"]),
                "acceptance_criteria": list(task["acceptance_criteria"]),
                "leader_id": task["leader_id"],
                "context": "",
                "model": None,
            }

    def _owns(self, task, agent_id, attempt_id):
        return (
            task is not None
            and task["assigned_agent_id"] == agent_id
            and task["attempt_id"] == attempt_id
            and task["status"] in ("claimed", "in_progress", "verifying")
        )

    def owns_active_attempt(self, task_id, agent_id, attempt_id):
        with self._lock:
            task = self._tasks.get(task_id)
            return bool(
                self._owns(task, agent_id, attempt_id)
                and task["lease_expires_at"] is not None
                and task["lease_expires_at"] > self.now()
            )

    def renew_lease(self, task_id, agent_id, attempt_id, lease_seconds=90):
        if not 10 <= lease_seconds <= 3600:
            raise ValueError("lease_seconds must be between 10 and 3600")
        with self._lock:
            task = self._tasks.get(task_id)
            if not self._owns(task, agent_id, attempt_id):
                return False
            if task["lease_expires_at"] is None or task["lease_expires_at"] <= self.now():
                return False
            task["lease_expires_at"] = self.now() + timedelta(seconds=lease_seconds)
            return True

    def finish(self, task_id, agent_id, attempt_id, status, result=None):
        with self._lock:
            task = self._tasks.get(task_id)
            if not self._owns(task, agent_id, attempt_id):
                return False
            agent = self._agents.get(agent_id)
            if agent is not None:
                agent["active_tasks"] = max(0, agent["active_tasks"] - 1)
            task["status"] = status
            task["result"] = result or {}
            task["lease_expires_at"] = None
            return True

    def release(self, task_id, agent_id, attempt_id, reason="worker error"):
        with self._lock:
            task = self._tasks.get(task_id)
            if not self._owns(task, agent_id, attempt_id):
                return False
            agent = self._agents.get(agent_id)
            if agent is not None:
                agent["active_tasks"] = max(0, agent["active_tasks"] - 1)
            task["status"] = "failed" if task["attempts"] >= task["max_attempts"] else "ready"
            task["assigned_agent_id"] = None
            task["attempt_id"] = None
            task["lease_expires_at"] = None
            return True

    def get_task_owner(self, task_id):
        task = self._tasks.get(task_id)
        return task["owner_id"] if task else None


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
def queue_app(monkeypatch):
    monkeypatch.delenv("JARVIS_TASK_QUEUE_DATABASE_URL", raising=False)
    monkeypatch.delenv("DATABASE_URL", raising=False)
    fake = InMemoryAgentTaskQueueService()

    def _bind(name):
        def method(self, *args, **kwargs):
            return getattr(fake, name)(*args, **kwargs)

        return method

    for name in (
        "heartbeat",
        "enqueue",
        "claim_next",
        "renew_lease",
        "owns_active_attempt",
        "finish",
        "release",
        "get_task_owner",
    ):
        monkeypatch.setattr(AgentTaskQueueService, name, _bind(name))

    adapter = SimpleNamespace(engine=SimpleNamespace(dialect=SimpleNamespace(name="postgresql")))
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
        pytest.fail(
            "uvicorn test server did not become ready within 10s "
            f"(thread alive: {thread.is_alive()}, server.started: "
            f"{getattr(server, 'started', None)})"
        )
    yield fake, app, base_url
    server.should_exit = True
    thread.join(timeout=5)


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


def test_http_e2e_claimed_to_completed(queue_app):
    fake, app, base_url = queue_app
    client = TestClient(app)
    response = client.post(
        "/v1/agent-tasks",
        json={
            "task_id": "task-e2e-1",
            "objective": "Resuma o texto fornecido.",
            "required_tools": ["text_reasoning"],
        },
    )
    assert response.status_code == 200, response.text

    handler = FakeHandler()
    worker, http_client = _worker(base_url, handler)
    try:
        result = worker.run_once()
    finally:
        http_client.close()

    assert result["status"] == "completed"
    assert result["task_id"] == "task-e2e-1"
    assert handler.messages[0].payload["objective"] == "Resuma o texto fornecido."
    task = fake._tasks["task-e2e-1"]
    assert task["status"] == "completed"
    assert task["attempts"] == 1
    assert task["result"]["output"] == "resumo fake"
    assert fake._agents["mini-1"]["active_tasks"] == 0


def test_http_e2e_empty_queue_returns_none(queue_app):
    fake, app, base_url = queue_app
    handler = FakeHandler()
    worker, http_client = _worker(base_url, handler)
    try:
        assert worker.run_once() is None
    finally:
        http_client.close()
    assert handler.messages == []


def test_http_e2e_worker_without_grant_cannot_claim(queue_app):
    fake, app, base_url = queue_app
    client = TestClient(app)
    client.post(
        "/v1/agent-tasks",
        json={
            "task_id": "task-shell",
            "objective": "Execute algo no shell.",
            "required_tools": ["shell_execute"],
        },
    )
    handler = FakeHandler()
    worker, http_client = _worker(base_url, handler)
    try:
        assert worker.run_once() is None
    finally:
        http_client.close()
    assert fake._tasks["task-shell"]["status"] == "ready"


def test_http_e2e_lease_expiry_via_worker_and_stale_finish(queue_app):
    fake, app, base_url = queue_app
    client = TestClient(app)
    client.post(
        "/v1/agent-tasks",
        json={
            "task_id": "task-lease-2",
            "objective": "Tarefa com lease curto.",
            "required_tools": ["text_reasoning"],
        },
    )
    # Heartbeat + claim via the worker path, but stop before finish by
    # using a handler that blocks until the lease is forced to expire.
    # Simpler deterministic path: claim via HTTP, advance the fake clock,
    # reclaim with a new attempt, then finish with the stale attempt.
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

    fake.advance_clock(11)  # lease (10s) expired
    second = client.post(
        "/v1/agent-tasks/claim-next",
        json={"agent_id": "mini-1", "lease_seconds": 10},
        headers=HEADERS,
    )
    assert second.status_code == 200
    second_task = second.json()["task"]
    assert second_task is not None
    assert second_task["attempt_id"] != stale_attempt
    assert fake._tasks["task-lease-2"]["attempts"] == 2

    stale_finish = client.post(
        "/v1/agent-tasks/task-lease-2/finish",
        json={"agent_id": "mini-1", "attempt_id": stale_attempt, "status": "completed", "result": {}},
        headers=HEADERS,
    )
    assert stale_finish.status_code == 409
    assert fake._tasks["task-lease-2"]["status"] == "claimed"

    # The current attempt can finish normally.
    ok_finish = client.post(
        "/v1/agent-tasks/task-lease-2/finish",
        json={
            "agent_id": "mini-1",
            "attempt_id": second_task["attempt_id"],
            "status": "completed",
            "result": {"success": True},
        },
        headers=HEADERS,
    )
    assert ok_finish.status_code == 200
    assert fake._tasks["task-lease-2"]["status"] == "completed"


def test_http_e2e_handler_failure_releases_task(queue_app):
    fake, app, base_url = queue_app
    client = TestClient(app)
    client.post(
        "/v1/agent-tasks",
        json={
            "task_id": "task-fail",
            "objective": "Tarefa que falha no handler.",
            "required_tools": ["text_reasoning"],
        },
    )
    handler = FakeHandler(error=RuntimeError("boom"))
    worker, http_client = _worker(base_url, handler)
    try:
        with pytest.raises(RuntimeError, match="boom"):
            worker.run_once()
    finally:
        http_client.close()
    assert fake._tasks["task-fail"]["status"] == "ready"
    assert fake._agents["mini-1"]["active_tasks"] == 0
