from __future__ import annotations

import pytest

from app.multiagent.contracts import TaskSpec
from app.multiagent.scheduler import CostBenefitScheduler
from app.multiagent.text_reasoning_producer import (
    REQUIRED_TOOLS,
    TextReasoningProducer,
)


class FakeQueue:
    def __init__(self):
        self.calls = []

    def enqueue(self, task_id, objective, **kwargs):
        self.calls.append({"task_id": task_id, "objective": objective, **kwargs})
        return {"task_id": task_id, "status": "ready", **kwargs}


def test_producer_enqueues_text_reasoning_only():
    queue = FakeQueue()
    producer = TextReasoningProducer(queue)
    result = producer.produce("Resuma este relatório.", source="rotina-x")
    assert result["status"] == "ready"
    assert len(queue.calls) == 1
    call = queue.calls[0]
    assert call["required_tools"] == ["text_reasoning"]
    assert call["objective"] == "Resuma este relatório."
    assert call["task_type"] == "research"
    assert call["leader_id"] == "jarvis"
    assert call["idempotency_key"].startswith("text-reasoning:")


def test_producer_idempotency_key_is_deterministic():
    queue = FakeQueue()
    producer = TextReasoningProducer(queue)
    producer.produce("mesmo texto", source="fonte-a")
    producer.produce("mesmo texto", source="fonte-a")
    assert queue.calls[0]["idempotency_key"] == queue.calls[1]["idempotency_key"]
    producer.produce("texto diferente", source="fonte-a")
    assert queue.calls[2]["idempotency_key"] != queue.calls[0]["idempotency_key"]


def test_producer_rejects_empty_observation_or_source():
    producer = TextReasoningProducer(FakeQueue())
    with pytest.raises(ValueError):
        producer.produce("", source="fonte-a")
    with pytest.raises(ValueError):
        producer.produce("texto", source="")


def test_build_task_spec_is_text_reasoning_and_scheduler_eligible():
    producer = TextReasoningProducer(FakeQueue())
    spec = producer.build_task_spec("Analise isto.", source="rotina-y")
    assert isinstance(spec, TaskSpec)
    assert spec.required_tools == ("text_reasoning",)
    assert REQUIRED_TOOLS == ("text_reasoning",)

    from app.multiagent.contracts import AgentProfile

    scheduler = CostBenefitScheduler()
    agent = AgentProfile(agent_id="mini-1", available_tools=("text_reasoning",))
    assignment = scheduler.choose(spec, [agent], leader_id="jarvis")
    assert assignment.assigned_agent_id == "mini-1"

    from app.multiagent.scheduler import NoEligibleAgentError

    with pytest.raises(NoEligibleAgentError):
        scheduler.choose(
            spec,
            [AgentProfile(agent_id="mini-2", available_tools=())],
            leader_id="jarvis",
        )


def test_produce_from_routine_reuses_routine_key_format():
    queue = FakeQueue()
    producer = TextReasoningProducer(queue)
    producer.produce_from_routine("texto", routine_key="daily", run_key="2026-12-08")
    # Must match AgentTaskQueueService.trigger_routine's key exactly:
    # f"routine:{routine_key}:{run_key}:{task_owner or 'system'}"
    assert queue.calls[0]["idempotency_key"] == "routine:daily:2026-12-08:system"

    queue2 = FakeQueue()
    producer2 = TextReasoningProducer(queue2)
    producer2.produce_from_routine(
        "texto", routine_key="daily", run_key="2026-12-08", owner_id="owner-1"
    )
    assert queue2.calls[0]["idempotency_key"] == "routine:daily:2026-12-08:owner-1"
    assert queue2.calls[0]["owner_id"] == "owner-1"


class DedupQueue:
    """Fake queue with Postgres-like idempotency: same key -> same task."""

    def __init__(self):
        self.tasks = {}
        self.calls = []

    def enqueue(self, task_id, objective, **kwargs):
        self.calls.append({"task_id": task_id, "objective": objective, **kwargs})
        key = kwargs.get("idempotency_key")
        if key is not None and key in self.tasks:
            return self.tasks[key]
        task = {"task_id": task_id, "status": "ready", **kwargs}
        if key is not None:
            self.tasks[key] = task
        return task


def test_produce_from_routine_collides_with_trigger_routine_key():
    # Regression: producer used "routine:{key}:{run}" while trigger_routine
    # uses "routine:{key}:{run}:{owner or 'system'}", so producing and
    # triggering the same run enqueued two tasks. With the aligned key,
    # the second enqueue deduplicates to the first task.
    queue = DedupQueue()
    producer = TextReasoningProducer(queue)
    produced = producer.produce_from_routine(
        "texto da rotina", routine_key="daily", run_key="2026-12-08"
    )

    # Simulate trigger_routine's insert with its exact key formula.
    trigger_key = "routine:daily:2026-12-08:system"
    triggered = queue.enqueue(
        "trigger-task-id",
        "texto da rotina",
        idempotency_key=trigger_key,
        owner_id=None,
    )

    assert triggered["task_id"] == produced["task_id"]
    assert len(queue.tasks) == 1


def test_deterministic_key_has_no_delimiter_collision():
    # Regression: sha256(f"{source}\n{observation}") collides for
    # ("a\nb", "c") and ("a", "b\nc"). The second, distinct task was
    # silently dropped as a duplicate.
    queue = FakeQueue()
    producer = TextReasoningProducer(queue)
    producer.produce("c", source="a\nb")
    producer.produce("b\nc", source="a")
    assert queue.calls[0]["idempotency_key"] != queue.calls[1]["idempotency_key"]

    # Identical pairs must still be deterministic.
    queue2 = FakeQueue()
    producer2 = TextReasoningProducer(queue2)
    producer2.produce("c", source="a\nb")
    assert queue2.calls[0]["idempotency_key"] == queue.calls[0]["idempotency_key"]
