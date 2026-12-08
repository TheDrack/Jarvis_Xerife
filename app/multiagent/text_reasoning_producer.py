"""Minimal automatic producer of text-only multi-agent tasks.

Canonical path (ADR-008): the HTTP queue is the only production path, and
``text_reasoning`` is the only worker tool the credential allowlist grants.
This producer only enqueues — it performs no inference, touches no LLM and
needs no Supabase connection. Inference stays with whichever eligible worker
claims the task.

The queue sink is a Protocol, not the concrete service, so tests inject a
fake and production passes ``AgentTaskQueueService.enqueue`` (Postgres,
idempotency-key scoped by owner).
"""
from __future__ import annotations

import hashlib
import json
from typing import Any, Protocol
from uuid import uuid4

from app.multiagent.contracts import TaskSpec

REQUIRED_TOOLS: tuple[str, ...] = ("text_reasoning",)
PRODUCER_NAME = "text_reasoning_producer"
MAX_OBJECTIVE_CHARS = 10000  # EnqueueTaskRequest.objective limit.


class TaskQueueSink(Protocol):
    """Subset of AgentTaskQueueService.enqueue used by this producer."""

    def enqueue(
        self,
        task_id: str,
        objective: str,
        *,
        priority: int = 50,
        task_type: str = "general",
        required_tools: list[str] | None = None,
        constraints: list[Any] | None = None,
        acceptance_criteria: list[Any] | None = None,
        idempotency_key: str | None = None,
        leader_id: str = "jarvis",
        **kwargs: Any,
    ) -> dict[str, Any]: ...


def _deterministic_idempotency_key(source: str, observation: str) -> str:
    # Encode the pair unambiguously (JSON list) before hashing. Joining with
    # a delimiter such as "\n" would collide for distinct pairs like
    # ("a\nb", "c") and ("a", "b\nc"), silently dropping the second task
    # as a duplicate.
    payload = json.dumps(
        [source, observation], ensure_ascii=False, separators=(",", ":")
    ).encode("utf-8")
    digest = hashlib.sha256(payload).hexdigest()[:16]
    return f"text-reasoning:{digest}"


class TextReasoningProducer:
    """Build a text-only TaskSpec and enqueue it via the shared queue."""

    def __init__(
        self,
        queue: TaskQueueSink,
        *,
        leader_id: str = "jarvis",
        priority: int = 50,
        task_type: str = "research",
    ) -> None:
        self.queue = queue
        self.leader_id = leader_id
        self.priority = priority
        self.task_type = task_type

    def build_task_spec(
        self,
        observation: str,
        *,
        source: str,
        task_id: str | None = None,
    ) -> TaskSpec:
        if not isinstance(observation, str) or not observation.strip():
            raise ValueError("observation must not be empty")
        if not isinstance(source, str) or not source.strip():
            raise ValueError("source must not be empty")
        objective = observation.strip()
        if len(objective) > MAX_OBJECTIVE_CHARS:
            objective = objective[:MAX_OBJECTIVE_CHARS]
        return TaskSpec(
            task_id=task_id or str(uuid4()),
            objective=objective,
            required_tools=REQUIRED_TOOLS,
            task_type=self.task_type,
            constraints=(
                f"fonte: {source.strip()}",
                "apenas raciocínio textual; sem shell/browser/repositório",
            ),
            acceptance_criteria=(
                "resposta concisa e fundamentada no texto fornecido",
            ),
            metadata={"producer": PRODUCER_NAME, "source": source.strip()},
        )

    def produce(
        self,
        observation: str,
        *,
        source: str,
        idempotency_key: str | None = None,
        owner_id: str | None = None,
    ) -> dict[str, Any]:
        spec = self.build_task_spec(observation, source=source)
        key = idempotency_key or _deterministic_idempotency_key(
            source.strip(), observation.strip()
        )
        enqueue_kwargs: dict[str, Any] = {}
        if owner_id is not None:
            enqueue_kwargs["owner_id"] = owner_id
        return self.queue.enqueue(
            spec.task_id,
            spec.objective,
            priority=self.priority,
            task_type=spec.task_type,
            required_tools=list(spec.required_tools),
            constraints=list(spec.constraints),
            acceptance_criteria=list(spec.acceptance_criteria),
            idempotency_key=key,
            leader_id=self.leader_id,
            **enqueue_kwargs,
        )

    def produce_from_routine(
        self,
        observation: str,
        *,
        routine_key: str,
        run_key: str,
        owner_id: str | None = None,
    ) -> dict[str, Any]:
        """Enqueue with the same idempotency key trigger_routine() uses.

        AgentTaskQueueService.trigger_routine() builds
        ``routine:{routine_key}:{run_key}:{task_owner or 'system'}``.
        Using that exact key (including the owner segment) means producing
        and triggering the same routine run deduplicates to a single task
        instead of enqueueing two. It does not create a routine definition.
        """
        if not routine_key.strip() or not run_key.strip():
            raise ValueError("routine_key and run_key must not be empty")
        return self.produce(
            observation,
            source=f"routine:{routine_key.strip()}",
            idempotency_key=(
                f"routine:{routine_key.strip()}:{run_key.strip()}:"
                f"{owner_id or 'system'}"
            ),
            owner_id=owner_id,
        )
