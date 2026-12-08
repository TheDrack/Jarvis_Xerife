"""Unit tests for the per-agent ledger client, poller and worker helpers.

No Postgres and no MCP SDK are needed here: the client is tested against
a small in-memory fake service with the same interface as
AgentMessageService (publish_message / list_messages_page / get_message /
supersede_message). Real-Postgres behaviour is covered by the Fase 2 E2E.
"""
from __future__ import annotations

import uuid
from datetime import datetime, timedelta, timezone

import pytest

from app.application.services.agent_message_service import (
    cursor_from_row,
    decode_message_cursor,
    encode_message_cursor,
)
from app.multiagent.ledger_client import (
    LedgerAgentClient,
    LedgerPoller,
    consume_task_messages,
    enqueue_task_messages,
    publish_task_result,
    wrap_worker_with_ledger_publish,
)


def _row(message_id, sender, content, recipient=None, created_at=None):
    return {
        "message_id": str(message_id),
        "sender_agent": sender,
        "recipient_agent": recipient,
        "project": "jarvis_xerife",
        "message_type": "PROPOSAL",
        "content": content,
        "evidence": {},
        "correlation_id": None,
        "idempotency_key": None,
        "status": "active",
        "superseded_by": None,
        "superseded_at": None,
        "created_by": sender,
        "owner_id": "owner-1",
        "created_at": created_at or datetime(2026, 12, 8, 12, 0, tzinfo=timezone.utc),
        "updated_at": created_at or datetime(2026, 12, 8, 12, 0, tzinfo=timezone.utc),
    }


class FakeLedgerService:
    """In-memory stand-in for AgentMessageService, enforcing visibility."""

    def __init__(self):
        self.rows: list[dict] = []

    def publish_message(self, sender_agent, message_type, content, **kwargs):
        if kwargs.get("idempotency_key"):
            for row in self.rows:
                if row["idempotency_key"] == kwargs["idempotency_key"]:
                    return dict(row)
        # Distinct timestamps per row, like Postgres now(): the cursor
        # order (created_at, message_id) must match insertion order.
        stamp = datetime(2026, 12, 8, 12, 0, tzinfo=timezone.utc) + timedelta(
            seconds=len(self.rows)
        )
        row = _row(
            uuid.uuid4(),
            sender_agent,
            content,
            recipient=kwargs.get("recipient_agent"),
            created_at=stamp,
        )
        row["message_type"] = message_type
        row["correlation_id"] = kwargs.get("correlation_id")
        row["idempotency_key"] = kwargs.get("idempotency_key")
        row["created_by"] = kwargs.get("created_by")
        row["owner_id"] = kwargs.get("owner_id")
        self.rows.append(row)
        return dict(row)

    def list_messages_page(self, *, owner_id, cursor=None, limit=50, visible_to_agent=None, message_type=None, **_filters):
        rows = [r for r in self.rows if r["owner_id"] == owner_id]
        if message_type is not None:
            rows = [r for r in rows if r["message_type"] == message_type]
        rows.sort(key=lambda r: (r["created_at"], r["message_id"]))
        if visible_to_agent is not None:
            rows = [
                r
                for r in rows
                if r["recipient_agent"] in (None, visible_to_agent)
                or r["sender_agent"] == visible_to_agent
            ]
        if cursor is not None:
            created_at, message_id = decode_message_cursor(cursor)
            rows = [
                r
                for r in rows
                if (r["created_at"], r["message_id"]) > (created_at, message_id)
            ]
        page = rows[:limit]
        has_more = len(rows) > limit
        return {
            "messages": [dict(r) for r in page],
            "next_cursor": cursor_from_row(page[-1]) if has_more and page else None,
            "has_more": has_more,
        }

    def get_message(self, message_id, *, owner_id):
        for row in self.rows:
            if row["message_id"] == str(message_id) and row["owner_id"] == owner_id:
                return dict(row)
        return None

    def supersede_message(self, message_id, *, owner_id, superseded_by=None):
        for row in self.rows:
            if (
                row["message_id"] == str(message_id)
                and row["owner_id"] == owner_id
                and row["status"] == "active"
            ):
                row["status"] = "superseded"
                row["superseded_by"] = superseded_by
                return dict(row)
        return None


def _client(agent="muse", capabilities=("agent_message.publish", "agent_message.read")):
    return LedgerAgentClient(
        FakeLedgerService(), agent_id=agent, owner_id="owner-1", capabilities=capabilities
    )


def test_cursor_round_trip_and_invalid_cursor():
    created_at = datetime(2026, 12, 8, 12, 0, tzinfo=timezone.utc)
    message_id = str(uuid.uuid4())
    cursor = encode_message_cursor(created_at, message_id)
    assert decode_message_cursor(cursor) == (created_at, message_id)
    assert cursor_from_row(
        {"created_at": created_at, "message_id": message_id}
    ) == cursor
    for bad in ("", "not-a-cursor", "!!!", "aGVsbG8="):
        with pytest.raises(ValueError):
            decode_message_cursor(bad)


def test_client_forces_sender_and_enforces_capabilities():
    client = _client()
    message = client.publish("PROPOSAL", "Ola.", recipient_agent="chatgpt")
    assert message["sender_agent"] == "muse"
    assert message["created_by"] == "muse"

    read_only = _client(capabilities=("agent_message.read",))
    with pytest.raises(PermissionError):
        read_only.publish("PROPOSAL", "Sem grant.")
    publish_only = _client(capabilities=("agent_message.publish",))
    with pytest.raises(PermissionError):
        publish_only.list_page()
    with pytest.raises(PermissionError):
        publish_only.get(message["message_id"])


def test_client_visibility_and_supersede_rules():
    service = FakeLedgerService()
    muse = LedgerAgentClient(
        service, agent_id="muse", owner_id="owner-1",
        capabilities=("agent_message.publish", "agent_message.read"),
    )
    chatgpt = LedgerAgentClient(
        service, agent_id="chatgpt", owner_id="owner-1",
        capabilities=("agent_message.publish", "agent_message.read"),
    )
    private = muse.publish("PROPOSAL", "So para o Muse.", recipient_agent="muse")
    broadcast = muse.publish("QUESTION", "Para todos.")

    seen = chatgpt.list_page()["messages"]
    assert {m["message_id"] for m in seen} == {broadcast["message_id"]}
    assert chatgpt.get(private["message_id"]) is None
    assert chatgpt.supersede(private["message_id"]) is None

    superseded = muse.supersede(private["message_id"])
    assert superseded is not None
    assert superseded["status"] == "superseded"
    assert superseded["content"] == "So para o Muse."


def test_poller_resumes_after_disconnect_without_loss_or_duplication():
    service = FakeLedgerService()
    client = LedgerAgentClient(
        service, agent_id="muse", owner_id="owner-1",
        capabilities=("agent_message.publish", "agent_message.read"),
    )
    ids = [
        client.publish("PROPOSAL", f"Mensagem {i}.")["message_id"] for i in range(5)
    ]
    poller = LedgerPoller(client.list_page, limit=2)
    first = poller.poll_new()
    assert {m["message_id"] for m in first} == set(ids)
    assert len(first) == 5

    # Simulate a disconnect: a new poller resumes from the saved cursor.
    saved_cursor = poller.cursor
    assert saved_cursor is not None
    client.publish("PROPOSAL", "Mensagem 5.")
    resumed = LedgerPoller(client.list_page, cursor=saved_cursor, limit=2)
    rest = resumed.poll_new()
    assert len(rest) == 1
    assert rest[0]["content"] == "Mensagem 5."
    assert resumed.poll_new() == []


def test_publish_task_result_is_idempotent_and_traced():
    client = _client()
    first = publish_task_result(
        client, task_id="task-1", status="completed", result={"summary": "Feito."}
    )
    assert first["message_type"] == "RESULT"
    assert first["correlation_id"] == "task-1"
    assert first["idempotency_key"] == "ledger-result:task-1:completed"
    second = publish_task_result(
        client, task_id="task-1", status="completed", result={"summary": "Feito."}
    )
    assert second["message_id"] == first["message_id"]
    failed = publish_task_result(
        client, task_id="task-1", status="failed", result={"summary": "Falhou."}
    )
    assert failed["message_id"] != first["message_id"]


def test_consume_and_enqueue_task_messages_once():
    service = FakeLedgerService()
    muse = LedgerAgentClient(
        service, agent_id="muse", owner_id="owner-1",
        capabilities=("agent_message.publish", "agent_message.read"),
    )
    chatgpt = LedgerAgentClient(
        service, agent_id="chatgpt", owner_id="owner-1",
        capabilities=("agent_message.publish", "agent_message.read"),
    )
    chatgpt.publish(
        "TASK", "Investigar o ledger.", recipient_agent="muse", correlation_id="task-9"
    )
    chatgpt.publish("PROPOSAL", "Nao e tarefa.", recipient_agent="muse")

    tasks = consume_task_messages(muse)
    assert len(tasks) == 1
    assert tasks[0]["content"] == "Investigar o ledger."

    enqueued: list[dict] = []
    task_ids = enqueue_task_messages(muse, lambda **kwargs: enqueued.append(kwargs))
    assert task_ids == ["task-9"]
    assert enqueued[0]["idempotency_key"].startswith("ledger-task:")


def test_worker_wrapper_publishes_result_without_breaking_the_loop():
    published: list[dict] = []

    class FakeHttpClient:
        agent_id = "muse"

        def publish(self, message_type, content, **kwargs):
            published.append({"message_type": message_type, "content": content, **kwargs})
            return {"message_id": "x", **published[-1]}

    class FakeWorker:
        agent_id = "muse"
        closed = False

        def run_once(self):
            return {"task_id": "task-7", "status": "completed", "result": {"summary": "Ok."}}

        def close(self):
            self.closed = True

    worker = FakeWorker()
    wrapped = wrap_worker_with_ledger_publish(worker, FakeHttpClient())
    assert wrapped.agent_id == "muse"
    result = wrapped.run_once()
    assert result["task_id"] == "task-7"
    assert len(published) == 1
    assert published[0]["message_type"] == "RESULT"
    assert published[0]["correlation_id"] == "task-7"
    wrapped.close()
    assert worker.closed is True

    class FailingHttpClient(FakeHttpClient):
        def publish(self, *args, **kwargs):
            raise RuntimeError("ledger down")

    wrapped = wrap_worker_with_ledger_publish(FakeWorker(), FailingHttpClient())
    # A ledger failure must never mask the finished task.
    assert wrapped.run_once()["task_id"] == "task-7"
