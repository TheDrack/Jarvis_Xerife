"""Per-agent ledger clients, incremental polling, and worker helpers (ADR-010).

This module is the thin, transport-independent layer over
AgentMessageService and over the HTTP ledger API. It owns no database and
no ledger of its own: the in-process client calls the service, the HTTP
client calls POST/GET /v1/agent-messages with a worker token, and both
enforce the same identity rules as the router:

- sender_agent is always the authenticated agent_id, never payload.
- A client only sees messages addressed to it, broadcast to it, or sent
  by it (visible_to_agent in the service).
- Capabilities are checked before every call: agent_message.publish for
  publish/supersede, agent_message.read for list/get.
- Publication is idempotent: callers pass a stable idempotency_key and
  re-sending it returns the original message instead of duplicating it.

Polling is incremental and recoverable: LedgerPoller keeps the last
next_cursor returned by the server and resumes from it after a
disconnect. If the cursor is lost, the caller resumes with `since` and
deduplicates by message_id on the client side.
"""
from __future__ import annotations

import json
import logging
from typing import Any, Callable

import httpx

from app.adapters.infrastructure.agent_worker_credentials import (
    LEDGER_PUBLISH_CAPABILITY,
    LEDGER_READ_CAPABILITY,
)
from app.application.services.agent_message_service import (
    AgentMessageService,
    cursor_from_row,
    decode_message_cursor,
)

logger = logging.getLogger(__name__)

WORKER_TOKEN_HEADER = "X-Jarvis-Worker-Token"


def _require(capabilities: tuple[str, ...], capability: str) -> None:
    if capability not in tuple(capabilities or ()):
        raise PermissionError(f"Worker credential does not grant {capability}")


class LedgerAgentClient:
    """In-process ledger client for one authenticated agent."""

    def __init__(
        self,
        service: AgentMessageService,
        *,
        agent_id: str,
        owner_id: str | None,
        capabilities: tuple[str, ...] = (LEDGER_PUBLISH_CAPABILITY, LEDGER_READ_CAPABILITY),
    ) -> None:
        agent = str(agent_id or "").strip()
        # owner_id=None is the null scope: rows published without an
        # owner (owner_id IS NULL). Reads stay isolated by
        # visible_to_agent; publish/supersede still require an owner.
        owner = None if owner_id is None else str(owner_id).strip()
        if not agent or len(agent) > 200:
            raise ValueError("agent_id must contain between 1 and 200 characters")
        if owner is not None and (not owner or len(owner) > 200):
            raise ValueError("owner_id must contain between 1 and 200 characters")
        self.service = service
        self.agent_id = agent
        self.owner_id = owner
        self.capabilities = tuple(capabilities or ())

    def publish(
        self,
        message_type: str,
        content: str,
        *,
        recipient_agent: str | None = None,
        project: str = "jarvis_xerife",
        evidence: dict[str, Any] | None = None,
        correlation_id: str | None = None,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        _require(self.capabilities, LEDGER_PUBLISH_CAPABILITY)
        if self.owner_id is None:
            raise PermissionError("owner_id is required to publish to the ledger")
        return self.service.publish_message(
            self.agent_id,
            message_type,
            content,
            recipient_agent=recipient_agent,
            project=project,
            evidence=evidence,
            correlation_id=correlation_id,
            idempotency_key=idempotency_key,
            created_by=self.agent_id,
            owner_id=self.owner_id,
        )

    def list_page(
        self,
        *,
        cursor: str | None = None,
        limit: int = 50,
        message_type: str | None = None,
        correlation_id: str | None = None,
        status: str | None = None,
        since=None,
    ) -> dict[str, Any]:
        _require(self.capabilities, LEDGER_READ_CAPABILITY)
        return self.service.list_messages_page(
            owner_id=self.owner_id,
            message_type=message_type,
            correlation_id=correlation_id,
            status=status,
            since=since,
            cursor=cursor,
            limit=limit,
            visible_to_agent=self.agent_id,
        )

    def get(self, message_id: str) -> dict[str, Any] | None:
        _require(self.capabilities, LEDGER_READ_CAPABILITY)
        message = self.service.get_message(str(message_id), owner_id=self.owner_id)
        if message is None:
            return None
        visible = (
            message.get("recipient_agent") in (None, self.agent_id)
            or message.get("sender_agent") == self.agent_id
        )
        return message if visible else None

    def supersede(self, message_id: str, *, superseded_by: str | None = None) -> dict[str, Any] | None:
        _require(self.capabilities, LEDGER_PUBLISH_CAPABILITY)
        if self.owner_id is None:
            raise PermissionError("owner_id is required to supersede in the ledger")
        existing = self.service.get_message(str(message_id), owner_id=self.owner_id)
        if existing is None or existing.get("sender_agent") != self.agent_id:
            return None
        return self.service.supersede_message(
            str(message_id), owner_id=self.owner_id, superseded_by=superseded_by
        )


class LedgerHttpClient:
    """HTTP ledger client for a remote worker (Termux/Android/Render).

    Talks to the same /v1/agent-messages endpoints as any other caller,
    authenticating with X-Jarvis-Worker-Token. The server enforces
    identity, capability and visibility; this client only carries the
    token and the cursor. It never logs the token.
    """

    def __init__(
        self,
        base_url: str,
        worker_token: str,
        agent_id: str,
        *,
        client: httpx.Client | None = None,
    ) -> None:
        base = str(base_url or "").strip().rstrip("/")
        token = str(worker_token or "").strip()
        agent = str(agent_id or "").strip()
        if not base:
            raise ValueError("base_url must not be empty")
        if not token:
            raise ValueError("worker_token must not be empty")
        if not agent:
            raise ValueError("agent_id must not be empty")
        self.base_url = base
        self.agent_id = agent
        self._headers = {WORKER_TOKEN_HEADER: token, "Accept": "application/json"}
        self._client = client or httpx.Client(timeout=15.0)
        self._owns_client = client is None

    def close(self) -> None:
        if self._owns_client:
            self._client.close()

    def _raise_for(self, response: httpx.Response, action: str) -> None:
        if response.status_code < 400:
            return
        raise RuntimeError(
            f"Ledger {action} failed with HTTP {response.status_code}: "
            f"{response.text[:300]}"
        )

    def publish(
        self,
        message_type: str,
        content: str,
        *,
        recipient_agent: str | None = None,
        project: str = "jarvis_xerife",
        evidence: dict[str, Any] | None = None,
        correlation_id: str | None = None,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        payload: dict[str, Any] = {
            "message_type": message_type,
            "content": content,
            "project": project,
            "evidence": evidence or {},
        }
        if recipient_agent is not None:
            payload["recipient_agent"] = recipient_agent
        if correlation_id is not None:
            payload["correlation_id"] = correlation_id
        if idempotency_key is not None:
            payload["idempotency_key"] = idempotency_key
        response = self._client.post(
            f"{self.base_url}/v1/agent-messages", headers=self._headers, json=payload
        )
        self._raise_for(response, "publish")
        return response.json()

    def list_page(
        self,
        *,
        cursor: str | None = None,
        limit: int = 50,
        message_type: str | None = None,
        correlation_id: str | None = None,
        status: str | None = None,
    ) -> dict[str, Any]:
        params: dict[str, Any] = {"limit": limit}
        if cursor is not None:
            params["cursor"] = cursor
        if message_type is not None:
            params["message_type"] = message_type
        if correlation_id is not None:
            params["correlation_id"] = correlation_id
        if status is not None:
            params["status"] = status
        response = self._client.get(
            f"{self.base_url}/v1/agent-messages", headers=self._headers, params=params
        )
        self._raise_for(response, "list")
        return response.json()

    def get(self, message_id: str) -> dict[str, Any] | None:
        response = self._client.get(
            f"{self.base_url}/v1/agent-messages/{message_id}", headers=self._headers
        )
        if response.status_code == 404:
            return None
        self._raise_for(response, "get")
        return response.json()

    def supersede(self, message_id: str, *, superseded_by: str | None = None) -> dict[str, Any] | None:
        response = self._client.post(
            f"{self.base_url}/v1/agent-messages/{message_id}/supersede",
            headers=self._headers,
            json={"superseded_by": superseded_by},
        )
        if response.status_code == 404:
            return None
        self._raise_for(response, "supersede")
        return response.json()


class LedgerPoller:
    """Incremental polling over a list_page callable.

    Keeps the last cursor returned by the server. poll_new() returns only
    messages not seen before (deduplicated by message_id) and advances
    the cursor; after a disconnect the caller creates a new poller with
    the saved cursor and resumes without loss or duplication.
    """

    def __init__(
        self,
        list_page: Callable[..., dict[str, Any]],
        *,
        cursor: str | None = None,
        limit: int = 50,
    ) -> None:
        if cursor is not None:
            decode_message_cursor(cursor)  # Fail fast on an invalid cursor.
        self._list_page = list_page
        self.cursor = cursor
        self.limit = limit
        self._seen: set[str] = set()

    def poll_once(self, **filters: Any) -> tuple[list[dict[str, Any]], str | None, bool]:
        page = self._list_page(cursor=self.cursor, limit=self.limit, **filters)
        messages = list(page.get("messages") or [])
        next_cursor = page.get("next_cursor")
        has_more = bool(page.get("has_more"))
        if next_cursor is not None:
            self.cursor = next_cursor
        elif messages:
            # Last page: advance past the last row seen, so the next poll
            # only returns messages published after it.
            self.cursor = cursor_from_row(messages[-1])
            next_cursor = self.cursor
        return messages, next_cursor, has_more

    def poll_new(self, **filters: Any) -> list[dict[str, Any]]:
        """Return unseen messages, advancing through all available pages."""
        fresh: list[dict[str, Any]] = []
        while True:
            messages, _next_cursor, has_more = self.poll_once(**filters)
            for message in messages:
                message_id = str(message.get("message_id") or "")
                if message_id and message_id not in self._seen:
                    self._seen.add(message_id)
                    fresh.append(message)
            if not has_more:
                break
        return fresh

    def reset(self, cursor: str | None = None) -> None:
        if cursor is not None:
            decode_message_cursor(cursor)
        self.cursor = cursor
        self._seen = set()


def publish_task_result(
    client: Any,
    *,
    task_id: str,
    status: str,
    result: Any,
    recipient_agent: str | None = None,
) -> dict[str, Any]:
    """Publish a RESULT message for a finished task, idempotently.

    correlation_id is the task_id, so the result is traceable to the task;
    idempotency_key includes the status, so a failed attempt does not block
    a later completed attempt for the same task, while a repeated publish
    of the same outcome returns the original message.
    """
    task = str(task_id or "").strip()
    outcome = str(status or "").strip() or "unknown"
    if not task:
        raise ValueError("task_id must not be empty")
    summary = ""
    if isinstance(result, dict):
        summary = str(result.get("summary") or result.get("text") or "")[:500]
    elif result is not None:
        summary = str(result)[:500]
    content = f"Task {task} {outcome}."
    if summary:
        content += f" {summary}"
    return client.publish(
        "RESULT",
        content,
        recipient_agent=recipient_agent,
        evidence={"task_id": task, "status": outcome},
        correlation_id=task,
        idempotency_key=f"ledger-result:{task}:{outcome}",
    )


def consume_task_messages(
    client: Any,
    *,
    limit: int = 50,
) -> list[dict[str, Any]]:
    """Poll TASK messages addressed to this agent (or broadcast to it)."""
    page = client.list_page(limit=limit, message_type="TASK")
    return list(page.get("messages") or [])


def enqueue_task_messages(
    client: Any,
    enqueue: Callable[..., Any],
    *,
    limit: int = 50,
) -> list[str]:
    """Enqueue each unseen TASK message from the ledger, once.

    enqueue is called as enqueue(task_id=..., objective=..., idempotency_key=...)
    with task_id taken from correlation_id when present, else message_id.
    Returns the task_ids enqueued in this call.
    """
    enqueued: list[str] = []
    for message in consume_task_messages(client, limit=limit):
        task_id = str(message.get("correlation_id") or message.get("message_id") or "").strip()
        if not task_id:
            continue
        enqueue(
            task_id=task_id,
            objective=str(message.get("content") or ""),
            idempotency_key=f"ledger-task:{message.get('message_id')}",
        )
        enqueued.append(task_id)
    return enqueued


def wrap_worker_with_ledger_publish(worker: Any, http_client: LedgerHttpClient, **kwargs: Any):
    """Wrap a queue worker so finished tasks also publish a RESULT message.

    Delegates run_once/close/agent_id to the wrapped worker. After a
    run_once that returns a task result, publishes the RESULT through the
    HTTP ledger client. A ledger failure is logged and never crashes the
    worker loop or masks the task result: the task already finished in
    the queue, and the publish is retried idempotently on the next run
    only if the caller re-invokes it. No user JWT is used.
    """

    class _LedgerPublishingWorker:
        def __init__(self, wrapped: Any, ledger: LedgerHttpClient) -> None:
            self._wrapped = wrapped
            self._ledger = ledger
            self.agent_id = getattr(wrapped, "agent_id", ledger.agent_id)

        def run_once(self):
            result = self._wrapped.run_once()
            if isinstance(result, dict) and result.get("task_id"):
                try:
                    publish_task_result(
                        self._ledger,
                        task_id=str(result["task_id"]),
                        status=str(result.get("status") or "unknown"),
                        result=result.get("result"),
                        **kwargs,
                    )
                except Exception as exc:  # noqa: BLE001 - never break the worker loop
                    logger.warning(
                        "Ledger RESULT publish failed for task %s (%s)",
                        result.get("task_id"),
                        type(exc).__name__,
                    )
            return result

        def close(self):
            closer = getattr(self._wrapped, "close", None)
            if callable(closer):
                closer()

        def __getattr__(self, name: str):
            return getattr(self._wrapped, name)

    return _LedgerPublishingWorker(worker, http_client)


__all__ = [
    "LedgerAgentClient",
    "LedgerHttpClient",
    "LedgerPoller",
    "consume_task_messages",
    "enqueue_task_messages",
    "publish_task_result",
    "wrap_worker_with_ledger_publish",
]
