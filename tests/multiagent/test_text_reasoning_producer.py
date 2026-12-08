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
    assert queue.calls[0]["idempotency_key"] == "routine:daily:2026-12-08"
