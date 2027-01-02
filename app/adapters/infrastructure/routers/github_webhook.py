"""Authenticated inbound GitHub webhook receiver.

Configure GITHUB_WEBHOOK_SECRET in the runtime environment. Never commit the
secret or accept unsigned deliveries.

Fase 3 (ADR-011): comments on issues and pull requests flow into the
inter-agent message ledger (ADR-009/010) instead of being only logged.
The mapping is deliberately narrow and read-only with respect to GitHub:
only ``issue_comment`` and ``pull_request_review_comment`` with action
``created`` are published, the sender is always ``github:<login>`` (never
``muse`` or ``chatgpt``, which belong to worker principals), and nothing
in the payload is executed. Delivery deduplication is durable: the ledger
idempotency key is derived from the GitHub delivery id, so a redelivery
after a process restart returns the original message instead of a
duplicate row. The in-memory seen-delivery set is only a fast path.
"""
import hashlib
import hmac
import json
import logging
import os
from collections import OrderedDict
from functools import lru_cache
from typing import Any

from fastapi import APIRouter, HTTPException, Request, status
from sqlalchemy import create_engine
from sqlalchemy.exc import IntegrityError

from app.application.services.agent_message_service import (
    AgentMessageService,
    MessageLedgerUnavailable,
)

logger = logging.getLogger(__name__)
_MAX_DELIVERIES = 2048
_MAX_CONTENT = 16000
_WEBHOOK_SENDER = "github-webhook"
_WORKER_OWNER_ENV = "JARVIS_LEDGER_WORKER_OWNER_ID"

# Events that carry a human comment worth routing to the agents. Every
# other event is acknowledged and ignored: the ledger is a conversation
# channel, not a mirror of the GitHub event stream.
_MAPPABLE_EVENTS = frozenset({"issue_comment", "pull_request_review_comment"})


def verify_github_signature(secret: str, body: bytes, signature: str) -> bool:
    """Return True only for a valid GitHub SHA-256 HMAC signature."""
    if not signature.startswith("sha256="):
        return False
    expected = "sha256=" + hmac.new(
        secret.encode("utf-8"), body, hashlib.sha256
    ).hexdigest()
    return hmac.compare_digest(expected, signature)


def map_github_comment_to_message(
    event: str, payload: dict[str, Any], delivery_id: str
) -> dict[str, Any] | None:
    """Map a GitHub webhook delivery to ledger publish kwargs, or None.

    Pure function: no I/O, no secrets, safe to unit-test on its own.
    Returns None for events that must not reach the ledger (other event
    types, non-"created" actions, bot authors, empty bodies, malformed
    payloads). The sender is ``github:<login>`` so a GitHub author can
    never impersonate a worker agent, even if their login were "muse"
    or "chatgpt".
    """
    if event not in _MAPPABLE_EVENTS:
        return None
    if payload.get("action") != "created":
        return None
    comment = payload.get("comment")
    if not isinstance(comment, dict):
        return None
    body = comment.get("body")
    if not isinstance(body, str) or not body.strip():
        return None
    author = comment.get("user")
    if not isinstance(author, dict):
        return None
    login = str(author.get("login") or "").strip()
    if not login:
        return None
    if str(author.get("type") or "") == "Bot":
        # Automated comments (CI summaries, bots) do not enter the agent
        # conversation; a human comment is what the agents need to see.
        return None

    repository = payload.get("repository")
    repo = (
        str(repository.get("full_name") or "").strip()
        if isinstance(repository, dict)
        else ""
    ) or "unknown"
    comment_url = str(comment.get("html_url") or "").strip()

    if event == "pull_request_review_comment":
        subject = payload.get("pull_request")
        number = subject.get("number") if isinstance(subject, dict) else None
        message_type = "REVIEW"
        correlation_id = f"github:pr:{repo}#{number}" if number is not None else None
    else:  # issue_comment
        subject = payload.get("issue")
        number = subject.get("number") if isinstance(subject, dict) else None
        is_pull_request = isinstance(subject, dict) and "pull_request" in subject
        message_type = "REVIEW" if is_pull_request else "QUESTION"
        scope = "pr" if is_pull_request else "issue"
        correlation_id = f"github:{scope}:{repo}#{number}" if number is not None else None

    label = f"{repo}#{number}" if number is not None else repo
    prefix = f"Comentário de {login} em {label}"
    if comment_url:
        prefix += f" ({comment_url})"
    prefix += ":\n\n"
    # The ledger rejects content over 16000 chars; truncate the body so
    # the published message always fits, marking the truncation.
    available = _MAX_CONTENT - len(prefix)
    text = body.strip()
    if len(text) > available:
        text = text[: max(0, available - len("\n… [truncado]"))] + "\n… [truncado]"
    content = prefix + text

    evidence: dict[str, Any] = {
        "github_event": event,
        "github_action": payload.get("action"),
        "repository": repo,
        "author": login,
    }
    if number is not None:
        evidence["number"] = number
    if comment_url:
        evidence["comment_url"] = comment_url
    if comment.get("id") is not None:
        evidence["comment_id"] = comment.get("id")

    return {
        "sender_agent": f"github:{login}",
        "message_type": message_type,
        "content": content,
        "recipient_agent": None,
        "project": "jarvis_xerife",
        "evidence": evidence,
        "correlation_id": correlation_id,
        "idempotency_key": f"github-webhook:{delivery_id}",
        "created_by": _WEBHOOK_SENDER,
    }


def _ledger_database_url() -> str | None:
    # Same shared PostgreSQL URL as the task queue and the message ledger
    # (ADR-008/009). No SQLite fallback: the ledger is shared state.
    value = (
        os.getenv("JARVIS_TASK_QUEUE_DATABASE_URL", "").strip()
        or os.getenv("DATABASE_URL", "").strip()
    )
    if not value:
        return None
    if value.startswith("postgres://"):
        value = "postgresql://" + value[len("postgres://"):]
    if value.startswith("postgresql://"):
        value = "postgresql+psycopg2://" + value[len("postgresql://"):]
    return value


def create_github_webhook_router(
    ledger_publish=None, ledger_owner_id: str | None = None
) -> APIRouter:
    """Build the webhook router.

    ``ledger_publish`` is an optional callable taking the mapped publish
    kwargs plus ``owner_id`` and returning the published ledger row; it
    exists so tests can inject a fake without a database. When it is
    None, publishing uses the real AgentMessageService over the shared
    PostgreSQL URL, with the worker ledger owner from
    JARVIS_LEDGER_WORKER_OWNER_ID (or ``ledger_owner_id`` when given).
    """
    router = APIRouter()
    seen_deliveries: OrderedDict[str, None] = OrderedDict()

    @lru_cache(maxsize=1)
    def ledger_engine():
        url = _ledger_database_url()
        if not url:
            return None
        return create_engine(url, pool_pre_ping=True, pool_recycle=300)

    def _worker_owner_id() -> str:
        owner_id = (ledger_owner_id or os.getenv(_WORKER_OWNER_ENV, "")).strip()
        if not owner_id:
            raise HTTPException(
                status_code=status.HTTP_503_SERVICE_UNAVAILABLE,
                detail=(
                    "GitHub webhook ledger delivery requires the operator to "
                    f"configure {_WORKER_OWNER_ENV} with the deployment owner id"
                ),
            )
        return owner_id

    def _publish_to_ledger(mapped: dict[str, Any]) -> dict[str, Any]:
        owner_id = _worker_owner_id()
        if ledger_publish is not None:
            return ledger_publish(owner_id=owner_id, **mapped)
        engine = ledger_engine()
        if engine is None or getattr(
            getattr(engine, "dialect", None), "name", None
        ) != "postgresql":
            raise HTTPException(
                status_code=status.HTTP_503_SERVICE_UNAVAILABLE,
                detail=(
                    "Shared agent message ledger requires JARVIS_TASK_QUEUE_DATABASE_URL or "
                    "DATABASE_URL pointing to the PostgreSQL database with the Jarvis "
                    "multi-agent migrations applied."
                ),
            )
        try:
            return AgentMessageService(engine).publish_message(
                owner_id=owner_id, **mapped
            )
        except MessageLedgerUnavailable as exc:
            raise HTTPException(
                status_code=status.HTTP_503_SERVICE_UNAVAILABLE, detail=str(exc)
            ) from exc
        except PermissionError as exc:
            raise HTTPException(
                status_code=status.HTTP_409_CONFLICT, detail=str(exc)
            ) from exc
        except IntegrityError as exc:
            raise HTTPException(
                status_code=status.HTTP_409_CONFLICT,
                detail="Message identifier already exists",
            ) from exc
        except ValueError as exc:
            raise HTTPException(
                status_code=status.HTTP_422_UNPROCESSABLE_ENTITY, detail=str(exc)
            ) from exc

    @router.post("/v1/github/webhook")
    async def receive_github_webhook(request: Request) -> dict:
        secret = os.getenv("GITHUB_WEBHOOK_SECRET", "").strip()
        if not secret:
            logger.error("GitHub webhook rejected: GITHUB_WEBHOOK_SECRET is not configured")
            raise HTTPException(
                status_code=status.HTTP_503_SERVICE_UNAVAILABLE,
                detail="GitHub webhook receiver is not configured",
            )

        signature = request.headers.get("X-Hub-Signature-256", "")
        event = request.headers.get("X-GitHub-Event", "")
        delivery_id = request.headers.get("X-GitHub-Delivery", "")
        if not signature or not event or not delivery_id:
            raise HTTPException(
                status_code=status.HTTP_400_BAD_REQUEST,
                detail="Required GitHub webhook headers are missing",
            )

        body = await request.body()
        if not verify_github_signature(secret, body, signature):
            raise HTTPException(
                status_code=status.HTTP_401_UNAUTHORIZED,
                detail="Invalid GitHub webhook signature",
            )

        try:
            payload = json.loads(body)
        except (json.JSONDecodeError, UnicodeDecodeError):
            raise HTTPException(
                status_code=status.HTTP_400_BAD_REQUEST,
                detail="Webhook payload must be valid JSON",
            )
        if not isinstance(payload, dict):
            raise HTTPException(
                status_code=status.HTTP_400_BAD_REQUEST,
                detail="Webhook payload must be a JSON object",
            )

        if delivery_id in seen_deliveries:
            seen_deliveries.move_to_end(delivery_id)
            return {"ok": True, "duplicate": True}

        # Keep only bounded, process-local delivery deduplication. Durable
        # deduplication is the ledger idempotency key (github-webhook:<id>):
        # a redelivery after a restart returns the original message.
        seen_deliveries[delivery_id] = None
        if len(seen_deliveries) > _MAX_DELIVERIES:
            seen_deliveries.popitem(last=False)

        action = payload.get("action")
        logger.info(
            "GitHub webhook received: event=%s action=%s delivery=%s",
            event,
            action if isinstance(action, str) else "-",
            delivery_id,
        )

        mapped = map_github_comment_to_message(event, payload, delivery_id)
        if mapped is None:
            return {
                "ok": True,
                "event": event,
                "delivery_id": delivery_id,
                "ledger": "ignored",
            }

        # A mappable comment that cannot reach the ledger is a 503, not a
        # silent drop: GitHub retries failed deliveries, so a transient
        # database outage recovers without losing the comment.
        message = _publish_to_ledger(mapped)
        logger.info(
            "GitHub webhook published to ledger: event=%s delivery=%s message=%s",
            event,
            delivery_id,
            message.get("message_id"),
        )
        return {
            "ok": True,
            "event": event,
            "delivery_id": delivery_id,
            "ledger": "published",
            "message_id": str(message.get("message_id")),
        }

    return router
