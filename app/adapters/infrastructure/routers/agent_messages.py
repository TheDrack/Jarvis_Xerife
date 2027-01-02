"""Authenticated API for the append-only inter-agent message ledger (ADR-009/010).

Fase 1: HTTP + Postgres only, no push. Consumers poll GET /v1/agent-messages.
Fase 2: per-agent worker identity (ADR-010). A caller is EITHER an
authenticated user (JWT, get_current_user) OR a worker token
(X-Jarvis-Worker-Token, AgentWorkerCredentialStore). Worker identity is
server-derived: sender_agent is forced to the principal's agent_id, and a
worker only sees messages addressed to it, broadcast to it, or sent by it.

Worker ledger scope: worker credentials carry no owner_id in the database
(jarvis_agent_credentials has principal_id, not owner_id), and the task
queue already operates owner-agnostically for workers. The ledger owner
for worker calls is therefore the deployment owner configured by the
operator in JARVIS_LEDGER_WORKER_OWNER_ID. Without it, worker ledger
calls fail closed (503). The operator must set it to the same owner id
the user JWT path yields, and must issue per-agent credentials with the
agent_message.publish / agent_message.read grants (see ADR-010).
Existing tokens are NOT upgraded automatically: grants are persisted per
credential, so a token issued with only text_reasoning stays that way.

A user JWT must never publish as "muse", "chatgpt", "claude" or "grok": those names belong
to worker principals. The owner publishes as "owner" (or any other name
except the reserved agent names).
"""
from __future__ import annotations

import inspect
import logging
import os
from collections.abc import Mapping
from datetime import datetime
from functools import lru_cache
from typing import Any, Literal
from uuid import UUID

from fastapi import APIRouter, HTTPException, Query, Request
from pydantic import BaseModel, Field
from sqlalchemy import create_engine
from sqlalchemy.exc import IntegrityError

from app.adapters.infrastructure.agent_worker_credentials import (
    LEDGER_PUBLISH_CAPABILITY,
    LEDGER_READ_CAPABILITY,
    AgentWorkerCredentialStore,
)
from app.application.services.agent_message_service import (
    AgentMessageService,
    MessageLedgerUnavailable,
)

logger = logging.getLogger(__name__)

MessageType = Literal[
    "DISCOVERY",
    "PROPOSAL",
    "QUESTION",
    "TASK",
    "RESULT",
    "REVIEW",
    "BLOCKER",
    "DECISION",
]

# Agent names owned by worker principals. A user JWT must not claim them.
RESERVED_AGENT_NAMES = frozenset({"muse", "chatgpt", "claude", "grok"})

WORKER_OWNER_ENV = "JARVIS_LEDGER_WORKER_OWNER_ID"
WORKER_TOKEN_HEADER = "X-Jarvis-Worker-Token"


class PublishMessageRequest(BaseModel):
    # Optional in the payload: a worker call ignores it (sender is forced
    # to the principal's agent_id) and a user call must supply it.
    sender_agent: str | None = Field(default=None, min_length=1, max_length=200)
    recipient_agent: str | None = Field(default=None, max_length=200)
    project: str = Field(default="jarvis_xerife", min_length=1, max_length=200)
    message_type: MessageType
    content: str = Field(min_length=1, max_length=16000)
    evidence: dict[str, Any] = Field(default_factory=dict)
    correlation_id: str | None = Field(default=None, max_length=250)
    idempotency_key: str | None = Field(default=None, max_length=250)


class SupersedeMessageRequest(BaseModel):
    superseded_by: str | None = Field(default=None, max_length=200)


def create_agent_messages_router(
    db_adapter, get_current_user, get_current_worker=None
) -> APIRouter:
    router = APIRouter(prefix="/v1", tags=["agent-messages"])

    @lru_cache(maxsize=1)
    def ledger_engine():
        # Same shared PostgreSQL URL as the task queue (ADR-008). The
        # general history adapter may use local SQLite, which is not a
        # shared multi-agent ledger.
        database_url = os.getenv("JARVIS_TASK_QUEUE_DATABASE_URL") or os.getenv("DATABASE_URL")
        if database_url:
            if database_url.startswith("postgres://"):
                database_url = "postgresql://" + database_url[len("postgres://"):]
            if database_url.startswith("postgresql://"):
                # Render installs psycopg2-binary; SQLAlchemy's default
                # postgresql:// dialect selects psycopg 3, which is not installed.
                database_url = "postgresql+psycopg2://" + database_url[len("postgresql://"):]
            return create_engine(database_url, pool_pre_ping=True, pool_recycle=300)
        engine = getattr(db_adapter, "engine", None) if db_adapter else None
        if engine is not None and engine.dialect.name == "postgresql":
            return engine
        return None

    def service() -> AgentMessageService:
        engine = ledger_engine()
        if engine is None:
            raise HTTPException(
                status_code=503,
                detail=(
                    "Shared agent message ledger requires JARVIS_TASK_QUEUE_DATABASE_URL or "
                    "DATABASE_URL pointing to the PostgreSQL database with the Jarvis "
                    "multi-agent migrations applied."
                ),
            )
        return AgentMessageService(engine)

    def authenticated_owner_id(user: Any) -> str:
        def identity_field(name: str):
            if isinstance(user, Mapping):
                return user.get(name)
            return getattr(user, name, None)

        value = identity_field("user_id") or identity_field("id")
        # AuthAdapter's environment-admin fallback has no database ID.
        if not value and identity_field("username") == "admin":
            value = "local-admin"
        owner_id = str(value or "").strip()
        if not owner_id or len(owner_id) > 200:
            raise HTTPException(
                status_code=401,
                detail="Authenticated user has no stable owner identity",
            )
        return owner_id

    def translate_error(exc: Exception) -> HTTPException:
        if isinstance(exc, MessageLedgerUnavailable):
            return HTTPException(status_code=503, detail=str(exc))
        if isinstance(exc, PermissionError):
            return HTTPException(status_code=403, detail=str(exc))
        if isinstance(exc, IntegrityError):
            return HTTPException(
                status_code=409,
                detail="Message identifier already exists",
            )
        if isinstance(exc, ValueError):
            return HTTPException(status_code=422, detail=str(exc))
        return HTTPException(status_code=500, detail="Message ledger operation failed")

    def _worker_owner_id() -> str:
        owner_id = os.getenv(WORKER_OWNER_ENV, "").strip()
        if not owner_id:
            raise HTTPException(
                status_code=503,
                detail=(
                    "Worker ledger access requires the operator to configure "
                    f"{WORKER_OWNER_ENV} with the deployment owner id"
                ),
            )
        return owner_id

    def _authenticate_worker(token: str):
        engine = ledger_engine()
        if engine is None or getattr(
            getattr(engine, "dialect", None), "name", None
        ) != "postgresql":
            raise HTTPException(
                status_code=503,
                detail="Worker credential registry requires the shared PostgreSQL ledger",
            )
        try:
            principal = AgentWorkerCredentialStore(engine).authenticate(token.strip())
        except Exception:
            logger.error("Worker credential lookup failed for the message ledger")
            raise HTTPException(
                status_code=503,
                detail="Worker credential registry is unavailable",
            ) from None
        if principal is None:
            raise HTTPException(
                status_code=401,
                detail="Worker credential is invalid, expired, or revoked",
                headers={"WWW-Authenticate": "JarvisWorker"},
            )
        return principal

    async def _call_user_dependency(bearer_token: str | None):
        """Call the injected get_current_user the way its signature expects.

        Production get_current_user takes a bearer token; test doubles take
        no arguments. Inspect the signature instead of assuming either.
        """
        try:
            params = [
                p
                for p in inspect.signature(get_current_user).parameters.values()
                if p.kind
                in (inspect.Parameter.POSITIONAL_ONLY, inspect.Parameter.POSITIONAL_OR_KEYWORD)
            ]
        except (TypeError, ValueError):
            params = []
        if params:
            # Production get_current_user takes a bearer token (its default
            # is a FastAPI Depends marker, not a usable token).
            result = get_current_user(bearer_token)
        else:
            result = get_current_user()
        if inspect.isawaitable(result):
            return await result
        return result

    def _bearer_token(request: Request) -> str | None:
        authorization = request.headers.get("Authorization", "")
        if authorization.lower().startswith("bearer "):
            return authorization[7:].strip() or None
        return None

    async def _resolve_caller(request: Request) -> dict[str, Any]:
        """Resolve the caller as a worker principal or an authenticated user.

        A present worker-token header always takes the worker path; the user
        dependency is not consulted for it. Without the header, the user
        JWT path applies. Either way the result carries the trusted
        agent/owner identity; nothing about identity comes from the body.
        """
        worker_token = request.headers.get(WORKER_TOKEN_HEADER, "")
        if isinstance(worker_token, str) and worker_token.strip():
            if get_current_worker is not None:
                principal = get_current_worker()
                if inspect.isawaitable(principal):
                    principal = await principal
                if principal is None:
                    raise HTTPException(
                        status_code=401,
                        detail="Worker credential is invalid, expired, or revoked",
                        headers={"WWW-Authenticate": "JarvisWorker"},
                    )
            else:
                principal = _authenticate_worker(worker_token)
            agent_id = str(getattr(principal, "agent_id", "") or "").strip()
            if not agent_id:
                raise HTTPException(status_code=401, detail="Worker credential has no agent identity")
            return {
                "kind": "worker",
                "agent_id": agent_id,
                "owner_id": _worker_owner_id(),
                "created_by": agent_id,
                "credential_id": str(getattr(principal, "credential_id", "") or ""),
                "capabilities": tuple(getattr(principal, "available_tools", ()) or ()),
            }
        try:
            user = await _call_user_dependency(_bearer_token(request))
        except HTTPException:
            raise
        except Exception:
            raise HTTPException(status_code=401, detail="Could not validate credentials") from None
        owner_id = authenticated_owner_id(user)
        return {
            "kind": "user",
            "agent_id": None,
            "owner_id": owner_id,
            "created_by": owner_id,
            "credential_id": "",
            "capabilities": (),
        }

    def _require_capability(caller: dict[str, Any], capability: str) -> None:
        if caller["kind"] != "worker":
            return
        if capability not in tuple(caller["capabilities"] or ()):
            raise HTTPException(
                status_code=403,
                detail=f"Worker credential does not grant {capability}",
            )

    def _audit(caller: dict[str, Any], action: str, message_id: str | None = None) -> None:
        # Audit identity and outcome only. Never log a token or a secret.
        logger.info(
            "agent-message %s kind=%s agent=%s credential=%s message=%s",
            action,
            caller["kind"],
            caller["agent_id"] or "-",
            caller["credential_id"] or "-",
            message_id or "-",
        )

    def _check_worker_filters(caller: dict[str, Any], *, recipient_agent, sender_agent) -> None:
        if caller["kind"] != "worker":
            return
        agent_id = caller["agent_id"]
        if recipient_agent is not None and recipient_agent != agent_id:
            raise HTTPException(
                status_code=403,
                detail="Worker credential is not authorized for this recipient",
            )
        if sender_agent is not None and sender_agent != agent_id:
            raise HTTPException(
                status_code=403,
                detail="Worker credential is not authorized for this sender",
            )

    @router.post("/agent-messages")
    async def publish_message(request: Request, payload: PublishMessageRequest):
        try:
            caller = await _resolve_caller(request)
            _require_capability(caller, LEDGER_PUBLISH_CAPABILITY)
            if caller["kind"] == "worker":
                claimed_sender = (payload.sender_agent or "").strip()
                if claimed_sender and claimed_sender != caller["agent_id"]:
                    raise HTTPException(
                        status_code=403,
                        detail="sender_agent must match the worker credential identity",
                    )
                sender_agent = caller["agent_id"]
            else:
                sender_agent = (payload.sender_agent or "").strip()
                if not sender_agent:
                    raise HTTPException(
                        status_code=422, detail="sender_agent is required for user publishing"
                    )
                if sender_agent in RESERVED_AGENT_NAMES:
                    raise HTTPException(
                        status_code=403,
                        detail=(
                            "sender_agent 'muse', 'chatgpt' and 'claude' belong to worker "
                            "principals; publish as the owner instead"
                        ),
                    )
            body = payload.model_dump()
            body["sender_agent"] = sender_agent
            body["created_by"] = caller["created_by"]
            body["owner_id"] = caller["owner_id"]
            message = service().publish_message(**body)
            _audit(caller, "publish", str(message.get("message_id")))
            return message
        except HTTPException:
            raise
        except Exception as exc:
            raise translate_error(exc) from exc

    @router.get("/agent-messages")
    async def list_messages(
        request: Request,
        recipient_agent: str | None = Query(default=None, max_length=200),
        sender_agent: str | None = Query(default=None, max_length=200),
        message_type: MessageType | None = Query(default=None),
        correlation_id: str | None = Query(default=None, max_length=250),
        status: Literal["active", "superseded"] | None = Query(default=None),
        since: datetime | None = Query(default=None),
        cursor: str | None = Query(default=None, max_length=2000),
        limit: int = Query(default=50, ge=1, le=200),
    ):
        try:
            caller = await _resolve_caller(request)
            _require_capability(caller, LEDGER_READ_CAPABILITY)
            _check_worker_filters(
                caller, recipient_agent=recipient_agent, sender_agent=sender_agent
            )
            page = service().list_messages_page(
                owner_id=caller["owner_id"],
                sender_agent=sender_agent,
                recipient_agent=recipient_agent,
                message_type=message_type,
                correlation_id=correlation_id,
                status=status,
                since=since,
                cursor=cursor,
                limit=limit,
                visible_to_agent=caller["agent_id"],
            )
            _audit(caller, "list")
            return page
        except HTTPException:
            raise
        except Exception as exc:
            raise translate_error(exc) from exc

    @router.get("/agent-messages/{message_id}")
    async def get_message(request: Request, message_id: UUID):
        try:
            caller = await _resolve_caller(request)
            _require_capability(caller, LEDGER_READ_CAPABILITY)
            message = service().get_message(str(message_id), owner_id=caller["owner_id"])
            if message is None:
                raise HTTPException(status_code=404, detail="Message not found")
            if caller["kind"] == "worker":
                agent_id = caller["agent_id"]
                visible = (
                    message.get("recipient_agent") in (None, agent_id)
                    or message.get("sender_agent") == agent_id
                )
                if not visible:
                    raise HTTPException(status_code=404, detail="Message not found")
            _audit(caller, "get", str(message_id))
            return message
        except HTTPException:
            raise
        except Exception as exc:
            raise translate_error(exc) from exc

    @router.post("/agent-messages/{message_id}/supersede")
    async def supersede_message(
        request: Request,
        message_id: UUID,
        payload: SupersedeMessageRequest,
    ):
        try:
            caller = await _resolve_caller(request)
            _require_capability(caller, LEDGER_PUBLISH_CAPABILITY)
            if caller["kind"] == "worker":
                existing = service().get_message(str(message_id), owner_id=caller["owner_id"])
                if existing is None or existing.get("sender_agent") != caller["agent_id"]:
                    raise HTTPException(
                        status_code=404,
                        detail="Message not found, belongs to another agent, or is already superseded",
                    )
            message = service().supersede_message(
                str(message_id),
                owner_id=caller["owner_id"],
                superseded_by=payload.superseded_by,
            )
            if message is None:
                raise HTTPException(
                    status_code=404,
                    detail="Message not found, belongs to another owner, or is already superseded",
                )
            _audit(caller, "supersede", str(message_id))
            return {"superseded": True, "message": message}
        except HTTPException:
            raise
        except Exception as exc:
            raise translate_error(exc) from exc

    return router
