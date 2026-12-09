"""Supervised polling runtime for a configured Jarvis mini-agent.

The runtime is opt-in and never fabricates agent presence: a heartbeat is
sent by the queue worker only after valid API and inference credentials load.
Failures use bounded exponential backoff and can be stopped without terminating
the API process.
"""
from __future__ import annotations

import logging
import os
import threading
import time
from collections.abc import Callable
from typing import Any

from app.adapters.infrastructure.agent_worker_credentials import worker_token_env_name

from .persistent_objective_agent import wrap_handler_with_objective_journal
from .priority_queue_mini_agent import PriorityQueueMiniAgent

logger = logging.getLogger(__name__)


def run_worker_loop(
    worker: Any,
    stop_event: Any,
    *,
    idle_interval_seconds: float = 2.0,
    min_error_backoff_seconds: float = 1.0,
    max_error_backoff_seconds: float = 30.0,
    on_error: Callable[[Exception], None] | None = None,
) -> None:
    """Continuously execute tasks, backing off on errors and stopping cleanly."""
    if idle_interval_seconds < 0:
        raise ValueError("idle_interval_seconds must be non-negative")
    if min_error_backoff_seconds <= 0 or max_error_backoff_seconds < min_error_backoff_seconds:
        raise ValueError("error backoff bounds are invalid")

    backoff = min_error_backoff_seconds
    try:
        while not stop_event.is_set():
            try:
                result = worker.run_once()
                backoff = min_error_backoff_seconds
                if result is None:
                    stop_event.wait(idle_interval_seconds)
                else:
                    logger.info(
                        "Agent worker finished task %s with status %s",
                        result.get("task_id"),
                        result.get("status"),
                    )
            except Exception as exc:  # noqa: BLE001 - supervision boundary
                if on_error is not None:
                    on_error(exc)
                else:
                    logger.exception(
                        "Agent worker iteration failed; retrying with backoff "
                        "(worker_id=%s, exception_type=%s, backoff_seconds=%.1f)",
                        getattr(worker, "agent_id", "unknown"),
                        type(exc).__name__,
                        backoff,
                    )
                stop_event.wait(backoff)
                backoff = min(max_error_backoff_seconds, backoff * 2)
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
    has_worker_api = bool(
        os.getenv("JARVIS_TASK_QUEUE_API_URL", "").strip()
        and all(worker_tokens.values())
    )
    if worker_token_configured and not has_worker_api:
        missing = []
        if not os.getenv("JARVIS_TASK_QUEUE_API_URL", "").strip():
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
        if not os.getenv("JARVIS_TASK_QUEUE_API_URL", "").strip():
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

    threads = [
        threading.Thread(
            target=run_worker_loop,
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
