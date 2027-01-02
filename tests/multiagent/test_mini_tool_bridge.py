"""MINI_TOOL_EXECUTOR_VERIFIED: claim -> execution -> result, fail-closed.

With the bridge flag on and the grant present, a claimed World Model
task executes through the ToolDispatcher and finishes with the tool
output. Without the grant it is refused before any repository read.
With the flag off the capability is not advertised, so the mini does
not claim the task. Text reasoning stays untouched.
"""
from __future__ import annotations

import json

import httpx

from app.adapters.infrastructure.intelligence.world_model_query_adapter import (
    WorldModelQueryAdapter,
)
from app.application.services.world_model_query import WorldModelQueryService
from app.multiagent.mini_tool_bridge import (
    advertised_tools,
    bridge_enabled,
    narrow_credential_tools,
)
from app.multiagent.priority_queue_mini_agent import PriorityQueueMiniAgent
from tests.application.test_world_model_query import (
    NOW,
    FakeHistory,
    FakeRepository,
    global_context,
    global_fixture,
)

CAPABILITY = "intelligence.world_model.read"


class FakeTextHandler:
    def __init__(self):
        self.messages = []

    def __call__(self, message):
        self.messages.append(message)
        return {"success": True, "output": "text summary"}


def _adapter(repo, history):
    return WorldModelQueryAdapter(
        service=WorldModelQueryService(repository=repo, history=history),
        context_provider=lambda now: global_context(),
        clock=lambda: NOW,
    )


def _worker(*, task, granted, enabled, adapter, calls, text_handler=None):
    def transport(request):
        body = json.loads(request.content)
        calls.append((request.url.path, body))
        if request.url.path.endswith("/heartbeat"):
            return httpx.Response(200, json={"status": "available"})
        if request.url.path.endswith("/claim-next"):
            return httpx.Response(200, json={"task": task})
        if request.url.path.endswith("/finish"):
            return httpx.Response(200, json={"accepted": True})
        raise AssertionError(request.url.path)

    client = httpx.Client(transport=httpx.MockTransport(transport))
    worker = PriorityQueueMiniAgent(
        api_base_url="https://jarvis.example",
        api_token="api-test-token",
        worker_token="worker-test-token",
        agent_id="mini-1",
        handler=text_handler or FakeTextHandler(),
        client=client,
        available_tools=list(granted),
        tool_bridge_enabled=enabled,
        tool_adapter=adapter,
    )
    return worker, client


def _world_model_task(entity_id):
    return {
        "task_id": "task-wm-1",
        "attempt_id": "00000000-0000-0000-0000-000000000101",
        "objective": "Consultar memoria do mundo",
        "leader_id": "muse",
        "required_tools": [CAPABILITY],
        "context": json.dumps(
            {
                "tool_call": {
                    "tool_id": "intelligence.world_model.query_entity",
                    "arguments": {"entity_id": entity_id, "limit": 10},
                }
            }
        ),
    }


def _world_model_task_via_constraints(entity_id):
    """The real queue shape: no ``context`` anywhere.

    ``EnqueueTaskRequest`` has no ``context`` field and the task table
    has no such column, so ``claim_next`` can only return columns. The
    structured ``tool_call`` travels in ``constraints`` (``list[Any]``
    on enqueue, ``jsonb`` in the table).
    """
    return {
        "task_id": "task-wm-constraints-1",
        "attempt_id": "00000000-0000-0000-0000-000000000103",
        "objective": "Consultar memoria do mundo",
        "leader_id": "muse",
        "required_tools": [CAPABILITY],
        "constraints": [
            "somente leitura",
            {
                "tool_call": {
                    "tool_id": "intelligence.world_model.query_entity",
                    "arguments": {"entity_id": entity_id, "limit": 10},
                }
            },
        ],
        "acceptance_criteria": [],
    }


def test_flag_off_by_default_and_capability_not_advertised():
    assert bridge_enabled({}) is False
    assert advertised_tools(
        ("text_reasoning", CAPABILITY), enabled=False
    ) == ("text_reasoning",)
    assert advertised_tools(
        ("text_reasoning", CAPABILITY), enabled=True
    ) == ("text_reasoning", CAPABILITY)


def test_server_heartbeat_narrows_executor_capability_only():
    credential = ("text_reasoning", CAPABILITY)
    # Bridge off locally: executor capability dropped, text kept.
    assert narrow_credential_tools(credential, ["text_reasoning"]) == [
        "text_reasoning"
    ]
    # Bridge on locally: kept. Local claims never widen the grant.
    assert narrow_credential_tools(
        credential, ["text_reasoning", CAPABILITY, "shell_execute"]
    ) == ["text_reasoning", CAPABILITY]
    # Older client advertising nothing: text kept, executor dropped.
    assert narrow_credential_tools(credential, []) == ["text_reasoning"]


def test_claim_execution_result_with_grant():
    obs, view = global_fixture()
    repo, history = FakeRepository([view]), FakeHistory([obs])
    entity_id = view.active_projection.projection.entity_id
    calls = []
    text_handler = FakeTextHandler()
    worker, client = _worker(
        task=_world_model_task(entity_id),
        granted=("text_reasoning", CAPABILITY),
        enabled=True,
        adapter=_adapter(repo, history),
        calls=calls,
        text_handler=text_handler,
    )
    try:
        result = worker.run_once()
    finally:
        client.close()

    assert result["status"] == "completed"
    assert calls[0][1]["available_tools"] == ["text_reasoning", CAPABILITY]
    finish = calls[-1][1]
    assert finish["status"] == "completed"
    assert finish["result"]["success"] is True
    assert finish["result"]["output"]["entity_id"] == entity_id
    assert finish["result"]["output"]["records"]
    assert text_handler.messages == []  # tool task never hits the text model
    assert repo.calls > 0


def test_claim_via_constraints_executes_tool_without_context():
    # Regression: a real claimed task has no context; deriving it from
    # the tool_call constraint is what lets the bridge execute instead
    # of failing with mini_tool_call_missing.
    obs, view = global_fixture()
    repo, history = FakeRepository([view]), FakeHistory([obs])
    entity_id = view.active_projection.projection.entity_id
    calls = []
    text_handler = FakeTextHandler()
    worker, client = _worker(
        task=_world_model_task_via_constraints(entity_id),
        granted=("text_reasoning", CAPABILITY),
        enabled=True,
        adapter=_adapter(repo, history),
        calls=calls,
        text_handler=text_handler,
    )
    try:
        result = worker.run_once()
    finally:
        client.close()

    assert result["status"] == "completed"
    finish = calls[-1][1]
    assert finish["status"] == "completed"
    assert finish["result"]["success"] is True
    assert finish["result"]["output"]["entity_id"] == entity_id
    assert finish["result"]["output"]["records"]
    assert text_handler.messages == []
    assert repo.calls > 0


def test_claim_via_constraints_without_grant_refused_before_any_read():
    obs, view = global_fixture()
    repo, history = FakeRepository([view]), FakeHistory([obs])
    entity_id = view.active_projection.projection.entity_id
    calls = []
    worker, client = _worker(
        task=_world_model_task_via_constraints(entity_id),
        granted=("text_reasoning",),
        enabled=True,
        adapter=_adapter(repo, history),
        calls=calls,
    )
    try:
        result = worker.run_once()
    finally:
        client.close()

    assert result["status"] == "failed"
    assert result["result"]["error_code"] == "mini_tool_grant_missing"
    assert repo.calls == 0
    assert history.calls == 0


def test_without_grant_refused_before_any_read():
    obs, view = global_fixture()
    repo, history = FakeRepository([view]), FakeHistory([obs])
    entity_id = view.active_projection.projection.entity_id
    calls = []
    worker, client = _worker(
        task=_world_model_task(entity_id),
        granted=("text_reasoning",),
        enabled=True,
        adapter=_adapter(repo, history),
        calls=calls,
    )
    try:
        result = worker.run_once()
    finally:
        client.close()

    assert result["status"] == "failed"
    assert result["result"]["error_code"] == "mini_tool_grant_missing"
    assert repo.calls == 0
    assert history.calls == 0


def test_flag_off_does_not_advertise_or_execute():
    obs, view = global_fixture()
    repo, history = FakeRepository([view]), FakeHistory([obs])
    entity_id = view.active_projection.projection.entity_id
    calls = []
    worker, client = _worker(
        task=_world_model_task(entity_id),
        granted=("text_reasoning", CAPABILITY),
        enabled=False,
        adapter=_adapter(repo, history),
        calls=calls,
    )
    try:
        result = worker.run_once()
    finally:
        client.close()

    # Not advertised at heartbeat, so a real queue would not claim it;
    # even if claimed, execution refuses before any read.
    assert calls[0][1]["available_tools"] == ["text_reasoning"]
    assert result["status"] == "failed"
    assert result["result"]["error_code"] == "mini_tool_bridge_disabled"
    assert repo.calls == 0
    assert history.calls == 0


def test_text_reasoning_intact_with_bridge_on():
    calls = []
    text_handler = FakeTextHandler()
    worker, client = _worker(
        task={
            "task_id": "task-text-1",
            "attempt_id": "00000000-0000-0000-0000-000000000102",
            "objective": "Resumir contexto",
            "required_tools": ["text_reasoning"],
            "context": "Uma observacao.",
        },
        granted=("text_reasoning", CAPABILITY),
        enabled=True,
        adapter=None,
        calls=calls,
        text_handler=text_handler,
    )
    try:
        result = worker.run_once()
    finally:
        client.close()

    assert result["status"] == "completed"
    assert result["result"]["output"] == "text summary"
    assert len(text_handler.messages) == 1
