"""Append-only ledger of messages between Jarvis agents (ADR-009, Fase 1).

The ledger is backed by the PostgreSQL migration
20261208130000_agent_message_ledger.sql and intentionally uses plain SQL
like AgentTaskQueueService: no new store, no new auth scheme, no push.
Consumers poll GET /v1/agent-messages.

Rules enforced here (and again by the database checks):
- Messages are never deleted and their content is never updated. A
  correction is a new message; supersede only flips status and records
  superseded_by/superseded_at.
- Every read/write is scoped to the authenticated owner (owner_id).
  sender_agent is the agent identity in the payload (e.g. "muse",
  "chatgpt") and is distinct from the owner identity.
- Re-publishing with the same idempotency_key returns the original
  message instead of duplicating it; a key owned by another owner is
  refused (same semantics as AgentTaskQueueService.enqueue).
- Payload that looks like it contains a credential is rejected before
  any database call. This is a safety net, not a secret detector: never
  publish tokens, API keys or passwords in a message.
"""
from __future__ import annotations

import json
import logging
import re
from datetime import datetime
from typing import Any
from uuid import UUID

from sqlalchemy import text

logger = logging.getLogger(__name__)

MESSAGE_TYPES = frozenset(
    {
        "DISCOVERY",
        "PROPOSAL",
        "QUESTION",
        "TASK",
        "RESULT",
        "REVIEW",
        "BLOCKER",
        "DECISION",
    }
)

MESSAGE_STATUSES = frozenset({"active", "superseded"})

# Conservative patterns for values that must never be published in a
# message: provider API keys, GitHub tokens and Jarvis worker tokens.
# Deliberately narrow to avoid false positives on ordinary prose.
_SECRET_PATTERNS = (
    re.compile(r"sk-[A-Za-z0-9_\-]{20,}"),
    re.compile(r"ghp_[A-Za-z0-9]{20,}"),
    re.compile(r"github_pat_[A-Za-z0-9_]{20,}"),
    re.compile(r"xox[baprs]-[A-Za-z0-9\-]{10,}"),
    re.compile(r"jarvisw_[A-Za-z0-9]{16,}"),
)

_MESSAGE_COLUMNS = (
    "message_id, sender_agent, recipient_agent, project, message_type, "
    "content, evidence, correlation_id, idempotency_key, status, "
    "superseded_by, superseded_at, created_by, owner_id, created_at, updated_at"
)


class MessageLedgerUnavailable(RuntimeError):
    """Raised when the database does not support the Postgres message ledger."""


class AgentMessageService:
    def __init__(self, engine):
        self.engine = engine

    def _ensure_postgres(self) -> None:
        if self.engine.dialect.name != "postgresql":
            raise MessageLedgerUnavailable(
                "The shared agent message ledger requires PostgreSQL and migrations "
                "20261208130000_agent_message_ledger.sql and "
                "20261208190000_agent_message_ledger_integrity.sql."
            )

    @staticmethod
    def _json(value: Any) -> str:
        return json.dumps(value if value is not None else {}, ensure_ascii=False)

    @staticmethod
    def _optional_identity(value: Any, field_name: str) -> str | None:
        if value is None:
            return None
        normalized = str(value).strip()
        if not normalized or len(normalized) > 200:
            raise ValueError(f"{field_name} must contain between 1 and 200 characters")
        return normalized

    @staticmethod
    def _optional_key(value: Any, field_name: str) -> str | None:
        if value is None:
            return None
        normalized = str(value).strip()
        if not normalized or len(normalized) > 250:
            raise ValueError(f"{field_name} must contain between 1 and 250 characters")
        return normalized

    @staticmethod
    def _reject_apparent_secret(content: str, evidence: Any) -> None:
        haystack = content + "\n" + json.dumps(evidence or {}, ensure_ascii=False, default=str)
        for pattern in _SECRET_PATTERNS:
            if pattern.search(haystack):
                raise ValueError(
                    "Message content appears to contain a credential. "
                    "Never publish tokens, API keys or passwords in a message."
                )

    @staticmethod
    def _validate_message_type(message_type: str) -> str:
        normalized = str(message_type or "").strip().upper()
        if normalized not in MESSAGE_TYPES:
            raise ValueError(
                f"message_type must be one of {', '.join(sorted(MESSAGE_TYPES))}"
            )
        return normalized

    def publish_message(
        self,
        sender_agent: str,
        message_type: str,
        content: str,
        *,
        recipient_agent: str | None = None,
        project: str = "jarvis_xerife",
        evidence: dict[str, Any] | None = None,
        correlation_id: str | None = None,
        idempotency_key: str | None = None,
        created_by: str | None = None,
        owner_id: str | None = None,
    ) -> dict[str, Any]:
        self._ensure_postgres()
        sender = self._optional_identity(sender_agent, "sender_agent")
        if sender is None:
            raise ValueError("sender_agent must contain between 1 and 200 characters")
        recipient = self._optional_identity(recipient_agent, "recipient_agent")
        project_name = self._optional_identity(project, "project")
        if project_name is None:
            raise ValueError("project must contain between 1 and 200 characters")
        normalized_type = self._validate_message_type(message_type)
        if not isinstance(content, str) or not 1 <= len(content.strip()) <= 16000:
            raise ValueError("content must contain between 1 and 16000 characters")
        if evidence is not None and not isinstance(evidence, dict):
            raise ValueError("evidence must be a JSON object")
        normalized_correlation = self._optional_key(correlation_id, "correlation_id")
        normalized_idempotency = self._optional_key(idempotency_key, "idempotency_key")
        normalized_creator = self._optional_identity(created_by, "created_by")
        normalized_owner = self._optional_identity(owner_id, "owner_id")
        self._reject_apparent_secret(content, evidence or {})
        with self.engine.begin() as conn:
            row = conn.execute(
                text(f"""
                    insert into public.jarvis_agent_message_ledger (
                        sender_agent, recipient_agent, project, message_type,
                        content, evidence, correlation_id, idempotency_key,
                        created_by, owner_id, status
                    ) values (
                        :sender_agent, :recipient_agent, :project, :message_type,
                        :content, cast(:evidence as jsonb), :correlation_id,
                        :idempotency_key, :created_by, :owner_id, 'active'
                    )
                    on conflict (idempotency_key) where idempotency_key is not null
                    do nothing
                    returning {_MESSAGE_COLUMNS}
                """),
                {
                    "sender_agent": sender,
                    "recipient_agent": recipient,
                    "project": project_name,
                    "message_type": normalized_type,
                    "content": content,
                    "evidence": self._json(evidence or {}),
                    "correlation_id": normalized_correlation,
                    "idempotency_key": normalized_idempotency,
                    "created_by": normalized_creator,
                    "owner_id": normalized_owner,
                },
            ).mappings().first()
            if row is None:
                if normalized_idempotency is None:
                    raise RuntimeError("message insert returned no row without an idempotency conflict")
                row = conn.execute(
                    text(f"""
                        select {_MESSAGE_COLUMNS}
                          from public.jarvis_agent_message_ledger
                         where idempotency_key = :idempotency_key
                           and owner_id is not distinct from :owner_id
                    """),
                    {
                        "idempotency_key": normalized_idempotency,
                        "owner_id": normalized_owner,
                    },
                ).mappings().first()
                if row is None:
                    raise PermissionError("idempotency_key already belongs to another owner")
        return dict(row)

    def list_messages(
        self,
        *,
        owner_id: str,
        sender_agent: str | None = None,
        recipient_agent: str | None = None,
        message_type: str | None = None,
        correlation_id: str | None = None,
        status: str | None = None,
        since: datetime | str | None = None,
        limit: int = 50,
    ) -> list[dict[str, Any]]:
        self._ensure_postgres()
        normalized_owner = self._optional_identity(owner_id, "owner_id")
        if normalized_owner is None:
            raise ValueError("owner_id must contain between 1 and 200 characters")
        sender = self._optional_identity(sender_agent, "sender_agent")
        recipient = self._optional_identity(recipient_agent, "recipient_agent")
        normalized_type = (
            self._validate_message_type(message_type) if message_type is not None else None
        )
        normalized_correlation = self._optional_key(correlation_id, "correlation_id")
        normalized_status = None
        if status is not None:
            normalized_status = str(status).strip().lower()
            if normalized_status not in MESSAGE_STATUSES:
                raise ValueError("status must be 'active' or 'superseded'")
        if not isinstance(limit, int) or isinstance(limit, bool) or not 1 <= limit <= 200:
            raise ValueError("limit must be between 1 and 200")
        params: dict[str, Any] = {"owner_id": normalized_owner, "limit": limit}
        conditions = ["owner_id = :owner_id"]
        if sender is not None:
            conditions.append("sender_agent = :sender_agent")
            params["sender_agent"] = sender
        if recipient is not None:
            # A broadcast message (recipient_agent IS NULL) is visible to
            # every agent of the owner, so a recipient filter matches both
            # addressed and broadcast messages.
            conditions.append("(recipient_agent = :recipient_agent OR recipient_agent IS NULL)")
            params["recipient_agent"] = recipient
        if normalized_type is not None:
            conditions.append("message_type = :message_type")
            params["message_type"] = normalized_type
        if normalized_correlation is not None:
            conditions.append("correlation_id = :correlation_id")
            params["correlation_id"] = normalized_correlation
        if normalized_status is not None:
            conditions.append("status = :status")
            params["status"] = normalized_status
        if since is not None:
            conditions.append("created_at >= :since")
            params["since"] = since
        where = " and ".join(conditions)
        # Without a cursor, start at the newest bounded window so polling
        # does not get stuck replaying the oldest page. With a cursor, page
        # forward from the oldest unseen row to avoid skipping intermediate
        # messages when more than one page exists after the cursor.
        order = "desc" if since is None else "asc"
        with self.engine.connect() as conn:
            rows = conn.execute(
                text(f"""
                    select {_MESSAGE_COLUMNS}
                      from public.jarvis_agent_message_ledger
                     where {where}
                     order by created_at {order}, message_id {order}
                     limit :limit
                """),
                params,
            ).mappings().all()
        if since is None:
            rows = reversed(rows)
        return [dict(row) for row in rows]

    def get_message(self, message_id: str, *, owner_id: str) -> dict[str, Any] | None:
        self._ensure_postgres()
        normalized_owner = self._optional_identity(owner_id, "owner_id")
        if normalized_owner is None:
            raise ValueError("owner_id must contain between 1 and 200 characters")
        try:
            message_uuid = UUID(str(message_id))
        except (ValueError, AttributeError, TypeError) as exc:
            raise ValueError("message_id must be a valid UUID") from exc
        with self.engine.connect() as conn:
            row = conn.execute(
                text(f"""
                    select {_MESSAGE_COLUMNS}
                      from public.jarvis_agent_message_ledger
                     where message_id = :message_id
                       and owner_id = :owner_id
                """),
                {"message_id": str(message_uuid), "owner_id": normalized_owner},
            ).mappings().first()
        return dict(row) if row else None

    def supersede_message(
        self,
        message_id: str,
        *,
        owner_id: str,
        superseded_by: str | None = None,
    ) -> dict[str, Any] | None:
        """Mark a message superseded without touching its content.

        Returns the updated row, or None when the message does not exist,
        belongs to another owner, or is already superseded.
        """
        self._ensure_postgres()
        normalized_owner = self._optional_identity(owner_id, "owner_id")
        if normalized_owner is None:
            raise ValueError("owner_id must contain between 1 and 200 characters")
        try:
            message_uuid = UUID(str(message_id))
        except (ValueError, AttributeError, TypeError) as exc:
            raise ValueError("message_id must be a valid UUID") from exc
        replacement_uuid: UUID | None = None
        if superseded_by is not None:
            try:
                replacement_uuid = UUID(str(superseded_by))
            except (ValueError, AttributeError, TypeError) as exc:
                raise ValueError("superseded_by must be a valid UUID") from exc
            if replacement_uuid == message_uuid:
                raise ValueError("superseded_by must differ from message_id")
        with self.engine.begin() as conn:
            if replacement_uuid is not None:
                replacement = conn.execute(
                    text("""
                        select message_id
                          from public.jarvis_agent_message_ledger
                         where message_id = :message_id
                           and owner_id = :owner_id
                    """),
                    {"message_id": str(replacement_uuid), "owner_id": normalized_owner},
                ).mappings().first()
                if replacement is None:
                    raise ValueError(
                        "superseded_by must reference an existing message of the same owner"
                    )
            row = conn.execute(
                text(f"""
                    update public.jarvis_agent_message_ledger
                       set status = 'superseded',
                           superseded_by = :superseded_by,
                           superseded_at = now(),
                           updated_at = now()
                     where message_id = :message_id
                       and owner_id = :owner_id
                       and status = 'active'
                    returning {_MESSAGE_COLUMNS}
                """),
                {
                    "message_id": str(message_uuid),
                    "owner_id": normalized_owner,
                    "superseded_by": (
                        str(replacement_uuid) if replacement_uuid is not None else None
                    ),
                },
            ).mappings().first()
        return dict(row) if row else None
