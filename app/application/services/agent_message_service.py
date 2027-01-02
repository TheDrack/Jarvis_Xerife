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
- Assessor explícito: a RESULT is a completion claim by its sender.
  publish_message stamps evidence["assessment"] computed by
  assess_completion (executor = sender; assessor from
  evidence["assessor"]; refs from evidence["evidence_refs"] plus the
  known keys pr/commit/ci/health/read_back/receipt/test_run). A
  sender-supplied "assessment" is overwritten, never trusted: the
  executor does not sign its own success. Without a distinct assessor
  or independent-path evidence the RESULT is still published, marked
  unverified/rejected, instead of blocking the flow.
- Fase 2 (ADR-010): list_messages_page returns an opaque
  (created_at, message_id) cursor for incremental polling, and
  visible_to_agent restricts a listing to messages addressed to, broadcast
  to, or sent by one agent. Identity is enforced by the router, not here.
"""
from __future__ import annotations

import base64
import binascii
import json
import logging
import re
from datetime import datetime, timezone
from typing import Any
from uuid import UUID

from sqlalchemy import text

from app.domain.orchestration.action_controls import (
    CompletionClaim,
    assess_completion,
)

logger = logging.getLogger(__name__)

# Evidence keys that name a verifiable artifact on another path; each
# becomes an evidence ref "<prefix>:<value>" for the assessor check.
_EVIDENCE_REF_KEYS = {
    "pr": "pr",
    "commit": "commit",
    "ci": "ci",
    "health": "health",
    "read_back": "read-back",
    "receipt": "receipt",
    "test_run": "test-run",
}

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


def encode_message_cursor(created_at: datetime, message_id: str) -> str:
    """Encode an opaque, stable polling cursor from (created_at, message_id).

    The ledger orders by (created_at asc, message_id asc); the tuple is the
    cursor, never message_id alone, because message_id is a random UUID and
    created_at alone can tie. Clients treat the value as opaque.
    """
    if created_at.tzinfo is None:
        created_at = created_at.replace(tzinfo=timezone.utc)
    payload = json.dumps(
        {
            "created_at": created_at.astimezone(timezone.utc).isoformat(),
            "message_id": str(message_id),
        },
        separators=(",", ":"),
        sort_keys=True,
    ).encode("utf-8")
    return base64.urlsafe_b64encode(payload).decode("ascii").rstrip("=")


def decode_message_cursor(cursor: str) -> tuple[datetime, str]:
    """Decode a cursor produced by encode_message_cursor; ValueError if invalid."""
    if not isinstance(cursor, str) or not cursor.strip():
        raise ValueError("cursor must be a non-empty string")
    padded = cursor.strip() + "=" * (-len(cursor.strip()) % 4)
    try:
        payload = json.loads(base64.urlsafe_b64decode(padded.encode("ascii")))
    except (ValueError, binascii.Error, UnicodeDecodeError) as exc:
        raise ValueError("cursor is not a valid message cursor") from exc
    if not isinstance(payload, dict):
        raise ValueError("cursor is not a valid message cursor")
    try:
        created_at = datetime.fromisoformat(str(payload["created_at"]))
        message_id = str(UUID(str(payload["message_id"])))
    except (KeyError, TypeError, ValueError, AttributeError) as exc:
        raise ValueError("cursor is not a valid message cursor") from exc
    if created_at.tzinfo is None:
        created_at = created_at.replace(tzinfo=timezone.utc)
    return created_at, message_id


def cursor_from_row(row: dict[str, Any]) -> str:
    """Build the cursor that resumes listing just after this row."""
    created_at = row["created_at"]
    if isinstance(created_at, str):
        created_at = datetime.fromisoformat(created_at.replace("Z", "+00:00"))
    return encode_message_cursor(created_at, str(row["message_id"]))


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
    def _assess_result_evidence(
        sender: str, content: str, evidence: dict[str, Any]
    ) -> dict[str, Any]:
        """Stamp the explicit-assessor verdict onto a RESULT's evidence.

        Convention: evidence["assessor"] names who assessed the work
        (must differ from the sender to count), evidence["evidence_refs"]
        lists refs, and known artifact keys (pr/commit/ci/health/
        read_back/receipt/test_run) each contribute one ref. Any
        sender-supplied "assessment" is replaced by the computed one.
        """
        refs: list[str] = []
        raw_refs = evidence.get("evidence_refs")
        if isinstance(raw_refs, (list, tuple)):
            refs.extend(r for r in raw_refs if isinstance(r, str) and r.strip())
        for key, prefix in _EVIDENCE_REF_KEYS.items():
            value = evidence.get(key)
            if (
                isinstance(value, (str, int))
                and not isinstance(value, bool)
                and str(value).strip()
            ):
                refs.append(f"{prefix}:{value}")
        assessor = evidence.get("assessor")
        assessment = assess_completion(
            sender,
            CompletionClaim(summary=content, evidence_refs=refs),
            assessor_id=assessor if isinstance(assessor, str) else None,
        )
        stamped = dict(evidence)
        stamped["assessment"] = assessment.to_dict()
        return stamped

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
        stored_evidence = evidence or {}
        if normalized_type == "RESULT":
            # Executor != assessor: stamp the verdict; never block the
            # publish, an unverified RESULT is marked, not dropped.
            stored_evidence = self._assess_result_evidence(
                sender, content, stored_evidence
            )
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
                    "evidence": self._json(stored_evidence),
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

    def _list_rows(
        self,
        *,
        owner_id: str | None,
        sender_agent: str | None = None,
        recipient_agent: str | None = None,
        message_type: str | None = None,
        correlation_id: str | None = None,
        status: str | None = None,
        since: datetime | str | None = None,
        cursor: tuple[datetime, str] | None = None,
        visible_to_agent: str | None = None,
        limit: int = 50,
    ) -> list[dict[str, Any]]:
        """Shared listing query; cursor is a (created_at, message_id) tuple.

        When visible_to_agent is set, only messages addressed to that agent,
        broadcast messages, or messages sent by that agent are returned.
        That is the per-agent isolation rule for worker tokens (ADR-010).
        """
        self._ensure_postgres()
        # owner_id=None is the null scope (rows published without an
        # owner); IS NOT DISTINCT FROM matches NULL only for None and
        # the exact owner otherwise. visible_to_agent still isolates.
        normalized_owner = self._optional_identity(owner_id, "owner_id")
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
        visible = self._optional_identity(visible_to_agent, "visible_to_agent")
        if not isinstance(limit, int) or isinstance(limit, bool) or not 1 <= limit <= 200:
            raise ValueError("limit must be between 1 and 200")
        params: dict[str, Any] = {"owner_id": normalized_owner, "limit": limit}
        conditions = ["owner_id is not distinct from :owner_id"]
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
        if visible is not None:
            conditions.append(
                "(recipient_agent = :visible_to_agent "
                "OR recipient_agent IS NULL "
                "OR sender_agent = :visible_to_agent)"
            )
            params["visible_to_agent"] = visible
        if cursor is not None:
            # Tuple comparison on the ledger's ordering key: stable even
            # when created_at ties, because message_id breaks the tie.
            conditions.append(
                "(created_at, message_id) > "
                "(:cursor_created_at, cast(:cursor_message_id as uuid))"
            )
            params["cursor_created_at"] = cursor[0]
            params["cursor_message_id"] = cursor[1]
        elif since is not None:
            conditions.append("created_at >= :since")
            params["since"] = since
        where = " and ".join(conditions)
        # Without a cursor or since, start at the newest bounded window so
        # polling does not get stuck replaying the oldest page. With a
        # cursor (or since), page forward from the oldest unseen row to
        # avoid skipping intermediate messages when more than one page
        # exists after the resume point. A cursor call has since None too,
        # so the window must key off the cursor as well, not only `since`.
        latest_window = cursor is None and since is None
        order = "desc" if latest_window else "asc"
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
        if latest_window:
            rows = reversed(rows)
        return [dict(row) for row in rows]

    def list_messages(
        self,
        *,
        owner_id: str | None,
        sender_agent: str | None = None,
        recipient_agent: str | None = None,
        message_type: str | None = None,
        correlation_id: str | None = None,
        status: str | None = None,
        since: datetime | str | None = None,
        limit: int = 50,
        visible_to_agent: str | None = None,
    ) -> list[dict[str, Any]]:
        return self._list_rows(
            owner_id=owner_id,
            sender_agent=sender_agent,
            recipient_agent=recipient_agent,
            message_type=message_type,
            correlation_id=correlation_id,
            status=status,
            since=since,
            visible_to_agent=visible_to_agent,
            limit=limit,
        )

    def list_messages_page(
        self,
        *,
        owner_id: str | None,
        sender_agent: str | None = None,
        recipient_agent: str | None = None,
        message_type: str | None = None,
        correlation_id: str | None = None,
        status: str | None = None,
        since: datetime | str | None = None,
        cursor: str | None = None,
        limit: int = 50,
        visible_to_agent: str | None = None,
    ) -> dict[str, Any]:
        """List one page with an opaque cursor for incremental polling.

        Returns {"messages": [...], "next_cursor": str | None, "has_more": bool}.
        When cursor is given it prevails over since: the cursor already
        encodes the resume point. A client that stores next_cursor and
        resumes with it after a disconnect receives only messages it has
        not seen, in order, without duplicates.

        Without a cursor or since, the first page is the newest `limit`
        messages in chronological order (#902 latest-page polling), so a
        live poller does not replay the whole history. A full-history
        walk anchors with `since` and then pages forward with the cursor.
        """
        cursor_tuple = decode_message_cursor(cursor) if cursor is not None else None
        rows = self._list_rows(
            owner_id=owner_id,
            sender_agent=sender_agent,
            recipient_agent=recipient_agent,
            message_type=message_type,
            correlation_id=correlation_id,
            status=status,
            since=since,
            cursor=cursor_tuple,
            visible_to_agent=visible_to_agent,
            limit=limit + 1,
        )
        latest_window = cursor_tuple is None and since is None
        if latest_window and len(rows) > limit:
            # The +1 probe row is the oldest of the newest window, not one
            # past the page end: drop it so the page holds exactly the
            # newest `limit` messages. Forward (cursor/since) paging keeps
            # the probe row at the end, where rows[:limit] already drops it.
            has_more = True
            page = rows[1:]
        else:
            has_more = len(rows) > limit
            page = rows[:limit]
        next_cursor = cursor_from_row(page[-1]) if has_more and page else None
        return {"messages": page, "next_cursor": next_cursor, "has_more": has_more}

    def get_message(
        self, message_id: str, *, owner_id: str | None
    ) -> dict[str, Any] | None:
        self._ensure_postgres()
        normalized_owner = self._optional_identity(owner_id, "owner_id")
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
                       and owner_id is not distinct from :owner_id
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
