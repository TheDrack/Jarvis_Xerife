"""Supervised polling runtime for a configured Jarvis mini-agent.

The runtime is opt-in and never fabricates agent presence: a heartbeat is
sent by the queue worker only after valid API and inference credentials load.
Failures use bounded exponential backoff and can be stopped without terminating
the API process.
"""
from __future__ import annotations

import logging
import os
import random
import threading
import time
from collections.abc import Callable
from functools import partial
from typing import Any

from app.adapters.infrastructure.agent_worker_credentials import worker_token_env_name

from .persistent_objective_agent import wrap_handler_with_objective_journal
from .priority_queue_mini_agent import (
    PriorityQueueMiniAgent,
    TaskQueueHTTPError,
    TaskQueueUnavailableError,
    resolve_task_queue_api_base_url,
)

logger = logging.getLogger(__name__)


# HTTP statuses that mean "the host is down/suspended on purpose"
# (Render free suspended or spinning up), not a worker bug.
UNAVAILABLE_HTTP_STATUSES = frozenset({502, 503, 504})


def _is_unavailable(exc: Exception) -> bool:
    if isinstance(exc, TaskQueueUnavailableError):
        return True
    return (
        isinstance(exc, TaskQueueHTTPError)
        and exc.status_code in UNAVAILABLE_HTTP_STATUSES
    )


def run_worker_loop(
    worker: Any,
    stop_event: Any,
    *,
    idle_interval_seconds: float = 2.0,
    max_idle_interval_seconds: float = 60.0,
    idle_backoff_multiplier: float = 2.0,
    jitter_ratio: float = 0.2,
    min_error_backoff_seconds: float = 1.0,
    max_error_backoff_seconds: float = 30.0,
    unavailable_min_backoff_seconds: float = 60.0,
    unavailable_max_backoff_seconds: float = 900.0,
    jitter: Callable[[float], float] | None = None,
    on_error: Callable[[Exception], None] | None = None,
) -> None:
    """Continuously execute tasks, backing off on errors and stopping cleanly.

    Render on demand (ADR-020): an empty queue no longer polls every
    2s forever. The idle wait starts short right after activity and
    doubles up to ``max_idle_interval_seconds`` (60s by default, with
    jitter so workers do not synchronize). A finished task loops
    immediately, so available work never waits out the idle interval.
    The heartbeat still precedes every claim, so claim eligibility
    (heartbeat timeout ``greatest(90, lease_seconds)`` in the claim
    RPC) is refreshed each cycle regardless of the idle spacing; the
    60s cap also stays well inside the 300s stale-agent health window.

    When the API is unavailable (HTTP 502/503/504 or a transport
    failure -- e.g. Render suspended), back off for minutes instead
    of hammering a host that is down on purpose.
    """
    if idle_interval_seconds < 0:
        raise ValueError("idle_interval_seconds must be non-negative")
    if max_idle_interval_seconds < idle_interval_seconds:
        raise ValueError("max_idle_interval_seconds must be >= idle_interval_seconds")
    if idle_backoff_multiplier < 1:
        raise ValueError("idle_backoff_multiplier must be >= 1")
    if not 0 <= jitter_ratio < 1:
        raise ValueError("jitter_ratio must be in [0, 1)")
    if min_error_backoff_seconds <= 0 or max_error_backoff_seconds < min_error_backoff_seconds:
        raise ValueError("error backoff bounds are invalid")
    if (
        unavailable_min_backoff_seconds <= 0
        or unavailable_max_backoff_seconds < unavailable_min_backoff_seconds
    ):
        raise ValueError("unavailable backoff bounds are invalid")

    def apply_jitter(seconds: float) -> float:
        if jitter is not None:
            return jitter(seconds)
        if jitter_ratio == 0 or seconds == 0:
            return seconds
        return seconds * random.uniform(1 - jitter_ratio, 1 + jitter_ratio)

    backoff = min_error_backoff_seconds
    unavailable_backoff = unavailable_min_backoff_seconds
    idle_wait = idle_interval_seconds
    try:
        while not stop_event.is_set():
            try:
                result = worker.run_once()
                backoff = min_error_backoff_seconds
                unavailable_backoff = unavailable_min_backoff_seconds
                if result is None:
                    stop_event.wait(apply_jitter(idle_wait))
                    idle_wait = min(
                        max_idle_interval_seconds,
                        idle_wait * idle_backoff_multiplier,
                    )
                else:
                    idle_wait = idle_interval_seconds
                    logger.info(
                        "Agent worker finished task %s with status %s",
                        result.get("task_id"),
                        result.get("status"),
                    )
            except Exception as exc:  # noqa: BLE001 - supervision boundary
                if _is_unavailable(exc):
                    wait_seconds = apply_jitter(unavailable_backoff)
                    unavailable_backoff = min(
                        unavailable_max_backoff_seconds, unavailable_backoff * 2
                    )
                else:
                    wait_seconds = backoff
                    backoff = min(max_error_backoff_seconds, backoff * 2)
                if on_error is not None:
                    on_error(exc)
                else:
                    logger.exception(
                        "Agent worker iteration failed; retrying with backoff "
                        "(worker_id=%s, exception_type=%s, backoff_seconds=%.1f)",
                        getattr(worker, "agent_id", "unknown"),
                        type(exc).__name__,
                        wait_seconds,
                    )
                stop_event.wait(wait_seconds)
    finally:
        close_worker = getattr(worker, "close", None)
        if callable(close_worker):
            close_worker()

DEFAULT_WORKER_SLOTS = 1
MAX_WORKER_SLOTS = 8


class WorkerGroup:
    """Joinable set of supervised worker threads.

    Keeps the historical ``(thread, stop_event)`` contract used by the API
    entrypoints while allowing several mini-agents to poll the queue at once.
    """

    def __init__(self, threads: list[threading.Thread]) -> None:
        self.threads = tuple(threads)

    @property
    def name(self) -> str:
        return ", ".join(thread.name for thread in self.threads)

    def join(self, timeout: float | None = None) -> None:
        """Join every worker, sharing one deadline across the whole group."""
        deadline = None if timeout is None else time.monotonic() + timeout
        for thread in self.threads:
            remaining = None if deadline is None else max(0.0, deadline - time.monotonic())
            thread.join(remaining)

    def is_alive(self) -> bool:
        return any(thread.is_alive() for thread in self.threads)


def _env_float(name: str, default: float) -> float:
    raw = os.getenv(name, "").strip()
    if not raw:
        return default
    try:
        return float(raw)
    except ValueError:
        logger.warning("%s is not a number; using %s", name, default)
        return default


def _configured_agent_id() -> str:
    return os.getenv("JARVIS_AGENT_ID", "mini-freellmapi-1").strip() or "mini-freellmapi-1"


def _configured_worker_count() -> int:
    raw = os.getenv("JARVIS_MINI_AGENT_WORKERS", "").strip()
    if not raw:
        return DEFAULT_WORKER_SLOTS
    try:
        requested = int(raw)
    except ValueError:
        logger.warning(
            "JARVIS_MINI_AGENT_WORKERS is not an integer; starting %d worker",
            DEFAULT_WORKER_SLOTS,
        )
        return DEFAULT_WORKER_SLOTS
    if requested < 1:
        logger.warning("JARVIS_MINI_AGENT_WORKERS must be at least 1; starting 1 worker")
        return 1
    if requested > MAX_WORKER_SLOTS:
        logger.warning("JARVIS_MINI_AGENT_WORKERS capped at %d workers", MAX_WORKER_SLOTS)
        return MAX_WORKER_SLOTS
    return requested


def _agent_ids(base_agent_id: str, count: int) -> list[str]:
    """Give every concurrent worker its own identity so claims stay isolated."""
    base = base_agent_id.strip() or "mini-freellmapi-1"
    if count <= 1:
        return [base]
    prefix = base.rstrip("0123456789").rstrip("-_.") or base
    return [f"{prefix}-{index}" for index in range(1, count + 1)]


def start_configured_worker() -> tuple[WorkerGroup, threading.Event] | None:
    """Start one daemon worker per configured slot when explicitly enabled."""
    enabled = os.getenv("JARVIS_MINI_AGENT_ENABLED", "false").strip().lower()
    if enabled not in {"1", "true", "yes", "on"}:
        logger.info(
            "Mini-agent runtime skipped: JARVIS_MINI_AGENT_ENABLED is not enabled"
        )
        return None

    # The HTTP path is the only queue backend. The legacy Supabase
    # service-role fallback was removed (ADR-008 §2.4): a worker without
    # per-agent tokens must fail loudly instead of silently running with
    # a shared privileged key. The owner confirmed on 2026-12-08 that
    # per-slot worker tokens exist in the Render dashboard.
    stop_event = threading.Event()
    slots = _configured_worker_count()
    agent_ids = _agent_ids(_configured_agent_id(), slots)

    allow_global_worker_token = len(agent_ids) == 1
    worker_tokens = {
        agent_id: (
            os.getenv(worker_token_env_name(agent_id), "").strip()
            or (
                os.getenv("JARVIS_TASK_QUEUE_WORKER_TOKEN", "").strip()
                if allow_global_worker_token
                else ""
            )
        )
        for agent_id in agent_ids
    }
    worker_token_configured = bool(
        os.getenv("JARVIS_TASK_QUEUE_WORKER_TOKEN", "").strip()
        or any(
            name.startswith("JARVIS_TASK_QUEUE_WORKER_TOKEN_")
            and os.getenv(name, "").strip()
            for name in os.environ
        )
    )
    # Queue routes authenticate each agent with its dedicated worker token; a
    # separate user JWT is not required for either remote or local inference.
    remote_inference = os.getenv("JARVIS_AGENT_REMOTE_INFERENCE", "false").strip().lower() in {
        "1", "true", "yes", "on"
    }
    has_api_caller = remote_inference or bool(
        os.getenv("JARVIS_TASK_QUEUE_API_TOKEN", "").strip()
        or (
            os.getenv("JARVIS_TASK_QUEUE_USERNAME", "").strip()
            and os.getenv("JARVIS_TASK_QUEUE_PASSWORD", "").strip()
        )
    )
    # Co-located workers (inside the Render API process) resolve to
    # localhost; external workers keep the configured public URL
    # (ADR-020). Presence of the resolved URL is what matters here.
    resolved_api_url = resolve_task_queue_api_base_url()
    has_worker_api = bool(resolved_api_url and all(worker_tokens.values()))
    if worker_token_configured and not has_worker_api:
        missing = []
        if not resolved_api_url:
            missing.append("JARVIS_TASK_QUEUE_API_URL")
        if not all(worker_tokens.values()):
            missing.append("one dedicated worker token per agent slot")
        raise RuntimeError(
            "Worker identity is configured but incomplete; missing: "
            + ", ".join(missing)
            + ". The global JARVIS_TASK_QUEUE_WORKER_TOKEN is valid only for a single slot."
        )

    if has_worker_api:
        logger.info("Mini-agent runtime using per-agent authenticated HTTP queue backend")
        workers = [
            PriorityQueueMiniAgent.from_env(
                agent_id=agent_id,
                worker_token=worker_tokens[agent_id],
            )
            for agent_id in agent_ids
        ]
    else:
        # Fail closed and loud: without a per-agent token there is no
        # worker, and no shared service-role key may stand in for one.
        missing = []
        if not resolved_api_url:
            missing.append("JARVIS_TASK_QUEUE_API_URL")
        if not all(worker_tokens.values()):
            missing.append(
                "JARVIS_TASK_QUEUE_WORKER_TOKEN[_<AGENT_ID>] "
                "one dedicated worker token per agent slot"
            )
        logger.error(
            "Mini-agent runtime configuration incomplete; missing variables: %s",
            ", ".join(missing),
        )
        raise RuntimeError(
            "Mini-agent runtime requires per-agent worker tokens; missing: "
            + ", ".join(missing)
            + ". Configure JARVIS_TASK_QUEUE_API_URL and one "
            "JARVIS_TASK_QUEUE_WORKER_TOKEN[_<AGENT_ID>] per slot; the "
            "legacy Supabase service-role fallback was removed (ADR-008)."
        )

    for worker in workers:
        handler = getattr(worker, "handler", None)
        if handler is not None:
            worker.handler = wrap_handler_with_objective_journal(handler)

    for worker in workers:
        handler = getattr(worker, "handler", None)
        if handler is not None:
            worker.handler = wrap_handler_with_objective_journal(handler)

    idle_min = _env_float("JARVIS_WORKER_IDLE_MIN_SECONDS", 2.0)
    idle_max = _env_float("JARVIS_WORKER_IDLE_MAX_SECONDS", 60.0)
    if idle_min <= 0 or idle_max < idle_min:
        logger.warning(
            "JARVIS_WORKER_IDLE_MIN/MAX_SECONDS invalid (%s/%s); "
            "falling back to 2/60",
            idle_min,
            idle_max,
        )
        idle_min, idle_max = 2.0, 60.0
    threads = [
        threading.Thread(
            target=partial(
                run_worker_loop,
                idle_interval_seconds=idle_min,
                max_idle_interval_seconds=idle_max,
            ),
            args=(worker, stop_event),
            name=f"JarvisAgentWorker-{worker.agent_id}",
            daemon=True,
        )
        for worker in workers
    ]
    for thread in threads:
        thread.start()
    logger.info(
        "Supervised mini-agent runtime started with %d worker(s): %s",
        len(workers),
        ", ".join(worker.agent_id for worker in workers),
    )
    return WorkerGroup(threads), stop_event
