"""Render on demand (ADR-020): idle polling must not burn bandwidth.

Covers the persistent HTTP client, growing idle backoff with a cap,
long backoff when the API is unavailable (Render suspended), task
pickup without waiting out the idle interval, co-located workers
resolving to localhost, and the keepalive workflow staying manual.
"""
from __future__ import annotations

from pathlib import Path
from threading import Event

import httpx
import pytest

from app.multiagent import priority_queue_mini_agent as mini_module
from app.multiagent.agent_worker_runtime import run_worker_loop, start_configured_worker
from app.multiagent.priority_queue_mini_agent import (
    PriorityQueueMiniAgent,
    TaskQueueHTTPError,
    TaskQueueUnavailableError,
    resolve_task_queue_api_base_url,
)

NO_JITTER = lambda seconds: seconds  # noqa: E731 - deterministic waits


class FakeWorker:
    agent_id = "fake-worker"

    def __init__(self, outcomes):
        self.outcomes = list(outcomes)
        self.calls = 0
        self.closed = False

    def run_once(self):
        self.calls += 1
        outcome = self.outcomes.pop(0) if self.outcomes else None
        if isinstance(outcome, Exception):
            raise outcome
        return outcome

    def close(self):
        self.closed = True


class StopAfterWait(Event):
    def __init__(self, waits=1):
        super().__init__()
        self.waits_left = waits
        self.waited = []

    def wait(self, timeout=None):
        self.waited.append(timeout)
        self.waits_left -= 1
        if self.waits_left <= 0:
            self.set()
        return self.is_set()


# --- idle backoff -------------------------------------------------------


def test_idle_backoff_grows_and_caps():
    worker = FakeWorker([None] * 8)
    stop = StopAfterWait(waits=8)
    run_worker_loop(
        worker, stop,
        idle_interval_seconds=2.0, max_idle_interval_seconds=60.0,
        jitter=NO_JITTER,
    )
    assert stop.waited == [2.0, 4.0, 8.0, 16.0, 32.0, 60.0, 60.0, 60.0]
    assert worker.closed


def test_available_task_does_not_wait_idle_interval():
    result = {"task_id": "t-1", "status": "completed"}
    worker = FakeWorker([result, result, None])
    stop = StopAfterWait(waits=1)
    run_worker_loop(worker, stop, jitter=NO_JITTER)
    # Two tasks ran back to back; the only wait is the idle one after
    # the queue finally came back empty, back at the short interval.
    assert worker.calls == 3
    assert stop.waited == [2.0]


def test_idle_backoff_resets_after_activity():
    result = {"task_id": "t-1", "status": "completed"}
    worker = FakeWorker([None, None, None, result, None])
    stop = StopAfterWait(waits=4)
    run_worker_loop(worker, stop, jitter=NO_JITTER)
    assert stop.waited == [2.0, 4.0, 8.0, 2.0]


def test_idle_jitter_stays_within_bounds():
    worker = FakeWorker([None] * 20)
    stop = StopAfterWait(waits=20)
    run_worker_loop(
        worker, stop,
        idle_interval_seconds=10.0, max_idle_interval_seconds=10.0,
        jitter_ratio=0.2,
    )
    assert all(8.0 <= waited <= 12.0 for waited in stop.waited)
    assert len(set(stop.waited)) > 1  # actually jittered, not constant


@pytest.mark.parametrize(
    "kwargs",
    [
        {"idle_interval_seconds": 10.0, "max_idle_interval_seconds": 5.0},
        {"idle_backoff_multiplier": 0.5},
        {"jitter_ratio": 1.0},
        {"jitter_ratio": -0.1},
        {"unavailable_min_backoff_seconds": 0},
        {
            "unavailable_min_backoff_seconds": 120.0,
            "unavailable_max_backoff_seconds": 60.0,
        },
    ],
)
def test_loop_rejects_invalid_idle_timing(kwargs):
    with pytest.raises(ValueError):
        run_worker_loop(FakeWorker([]), Event(), **kwargs)


# --- unavailable API (Render suspended) ---------------------------------


def test_http_503_uses_long_backoff_then_recovers():
    worker = FakeWorker([
        TaskQueueHTTPError(503, "/v1/agents/heartbeat"),
        TaskQueueHTTPError(503, "/v1/agents/heartbeat"),
        None,
    ])
    stop = StopAfterWait(waits=3)
    errors = []
    run_worker_loop(worker, stop, jitter=NO_JITTER, on_error=errors.append)
    assert stop.waited == [60.0, 120.0, 2.0]
    assert len(errors) == 2


def test_unavailable_backoff_caps_and_transport_errors_count():
    worker = FakeWorker([
        TaskQueueUnavailableError("unreachable"),
        TaskQueueHTTPError(502, "/v1/agents/heartbeat"),
        TaskQueueHTTPError(504, "/v1/agents/heartbeat"),
        TaskQueueHTTPError(503, "/v1/agents/heartbeat"),
    ])
    stop = StopAfterWait(waits=4)
    run_worker_loop(
        worker, stop, jitter=NO_JITTER, on_error=lambda exc: None,
        unavailable_min_backoff_seconds=60.0,
        unavailable_max_backoff_seconds=180.0,
    )
    assert stop.waited == [60.0, 120.0, 180.0, 180.0]


def test_generic_errors_keep_short_backoff():
    worker = FakeWorker([RuntimeError("bug"), None])
    stop = StopAfterWait(waits=2)
    run_worker_loop(worker, stop, jitter=NO_JITTER, on_error=lambda exc: None)
    assert stop.waited == [1.0, 2.0]


# --- persistent HTTP client ---------------------------------------------


def _idle_transport(calls):
    def handler(request):
        calls.append(request.url.path)
        if request.url.path.endswith("/heartbeat"):
            return httpx.Response(200, json={"status": "available"})
        return httpx.Response(200, json={"task": None})

    return httpx.MockTransport(handler)


def test_worker_reuses_one_http_client_across_polls(monkeypatch):
    calls = []
    created = []
    real_client = httpx.Client

    def counting_client(**kwargs):
        kwargs["transport"] = _idle_transport(calls)
        client = real_client(**kwargs)
        created.append(client)
        return client

    monkeypatch.setattr(mini_module.httpx, "Client", counting_client)
    worker = PriorityQueueMiniAgent(
        api_base_url="https://jarvis.example",
        api_token="jwt",
        worker_token="worker-token",
        agent_id="mini-1",
        handler=lambda message: {"success": True},
    )
    assert worker.run_once() is None
    assert worker.run_once() is None
    assert worker.run_once() is None
    assert len(created) == 1  # no new client (no TLS handshake) per poll
    assert len(calls) == 6  # heartbeat + claim per cycle
    assert not created[0].is_closed
    worker.close()
    assert created[0].is_closed


def test_worker_does_not_close_injected_client():
    calls = []
    client = httpx.Client(transport=_idle_transport(calls))
    worker = PriorityQueueMiniAgent(
        api_base_url="https://jarvis.example",
        api_token="jwt",
        worker_token="worker-token",
        agent_id="mini-1",
        handler=lambda message: {"success": True},
        client=client,
    )
    assert worker.run_once() is None
    worker.close()
    assert not client.is_closed
    client.close()


def test_transport_failure_raises_unavailable_error():
    def handler(request):
        raise httpx.ConnectError("connection refused", request=request)

    client = httpx.Client(transport=httpx.MockTransport(handler))
    worker = PriorityQueueMiniAgent(
        api_base_url="https://jarvis.example",
        api_token="jwt",
        worker_token="worker-token",
        agent_id="mini-1",
        handler=lambda message: {"success": True},
        client=client,
    )
    with pytest.raises(TaskQueueUnavailableError):
        worker.run_once()
    client.close()


# --- co-located workers resolve to localhost ----------------------------


def test_external_worker_keeps_configured_url(monkeypatch):
    monkeypatch.delenv("RENDER_EXTERNAL_URL", raising=False)
    monkeypatch.delenv("PORT", raising=False)
    assert (
        resolve_task_queue_api_base_url("https://jarvis-api.example.com")
        == "https://jarvis-api.example.com"
    )


def test_co_located_worker_uses_localhost(monkeypatch):
    monkeypatch.setenv("RENDER_EXTERNAL_URL", "https://jarvis-api.example.com")
    monkeypatch.setenv("PORT", "10000")
    assert (
        resolve_task_queue_api_base_url("https://jarvis-api.example.com")
        == "http://127.0.0.1:10000"
    )
    # No URL configured at all: localhost is the default in-process.
    assert resolve_task_queue_api_base_url("") == "http://127.0.0.1:10000"


def test_co_located_worker_keeps_foreign_url(monkeypatch):
    monkeypatch.setenv("RENDER_EXTERNAL_URL", "https://jarvis-api.example.com")
    monkeypatch.setenv("PORT", "10000")
    assert (
        resolve_task_queue_api_base_url("https://other.example.com")
        == "https://other.example.com"
    )


def test_co_located_worker_with_invalid_port_keeps_configured(monkeypatch):
    monkeypatch.setenv("RENDER_EXTERNAL_URL", "https://jarvis-api.example.com")
    monkeypatch.setenv("PORT", "not-a-port")
    assert (
        resolve_task_queue_api_base_url("https://jarvis-api.example.com")
        == "https://jarvis-api.example.com"
    )


def test_runtime_starts_co_located_without_configured_url(monkeypatch):
    class IdleWorker:
        agent_id = "co-located-mini"

        def run_once(self):
            return None

    monkeypatch.setenv("JARVIS_MINI_AGENT_ENABLED", "true")
    monkeypatch.delenv("JARVIS_TASK_QUEUE_API_URL", raising=False)
    monkeypatch.setenv("RENDER_EXTERNAL_URL", "https://jarvis-api.example.com")
    monkeypatch.setenv("PORT", "10000")
    monkeypatch.setenv("JARVIS_TASK_QUEUE_WORKER_TOKEN", "worker-credential")
    monkeypatch.setattr(
        "app.multiagent.agent_worker_runtime.PriorityQueueMiniAgent.from_env",
        lambda agent_id=None, worker_token=None: IdleWorker(),
    )
    runtime = start_configured_worker()
    assert runtime is not None
    group, stop = runtime
    stop.set()
    group.join(timeout=2)
    assert not group.is_alive()


# --- keepalive workflow stays manual ------------------------------------


def test_keepalive_workflow_has_no_schedule():
    workflow = (
        Path(__file__).resolve().parents[2]
        / ".github" / "workflows" / "keepalive.yml"
    ).read_text(encoding="utf-8")
    assert "workflow_dispatch" in workflow
    assert "schedule:" not in workflow
    assert "cron:" not in workflow
