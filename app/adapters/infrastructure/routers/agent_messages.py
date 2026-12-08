"""Authenticated API for the append-only inter-agent message ledger (ADR-009).

Fase 1: HTTP + Postgres only, no push. Consumers poll GET /v1/agent-messages.

Auth reuses the existing owner session (get_current_user), exactly like
POST /v1/agent-tasks: the authenticated user is the owner scope, and
sender_agent in the payload is the agent identity (e.g. "muse",
"chatgpt"), distinct from the owner. Worker tokens are NOT accepted here
in Fase 1 — they only grant text_reasoning for the task queue, and
expanding them is an operator decision reserved for Fase 2. Without an
authenticated user the dependency fails closed.
"""
from __future__ import annotations

import os
from collections.abc import Mapping
from datetime import datetime
from functools import lru_cache
from typing import Any, Literal
from uuid import UUID

from fastapi import APIRouter, Depends, HTTPException, Query
from pydantic import BaseModel, Field
from sqlalchemy import create_engine
from sqlalchemy.exc import IntegrityError

from app.application.services.agent_message_service import (
    AgentMessageService,
    MessageLedgerUnavailable,
)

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


class PublishMessageRequest(BaseModel):
    sender_agent: str = Field(min_length=1, max_length=200)
    recipient_agent: str | None = Field(default=None, max_length=200)
    project: str = Field(default="jarvis_xerife", min_length=1, max_length=200)
    message_type: MessageType
    content: str = Field(min_length=1, max_length=16000)
    evidence: dict[str, Any] = Field(default_factory=dict)
    correlation_id: str | None = Field(default=None, max_length=250)
    idempotency_key: str | None = Field(default=None, max_length=250)


class SupersedeMessageRequest(BaseModel):
    superseded_by: str | None = Field(default=None, max_length=200)


def create_agent_messages_router(db_adapter, get_current_user) -> APIRouter:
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

    @router.post("/agent-messages")
    async def publish_message(request: PublishMessageRequest, _user=Depends(get_current_user)):
        try:
            owner_id = authenticated_owner_id(_user)
            payload = request.model_dump()
            payload["created_by"] = owner_id
            payload["owner_id"] = owner_id
            return service().publish_message(**payload)
        except HTTPException:
            raise
        except Exception as exc:
            raise translate_error(exc) from exc

    @router.get("/agent-messages")
    async def list_messages(
        recipient_agent: str | None = Query(default=None, max_length=200),
        sender_agent: str | None = Query(default=None, max_length=200),
        message_type: MessageType | None = Query(default=None),
        correlation_id: str | None = Query(default=None, max_length=250),
        status: Literal["active", "superseded"] | None = Query(default=None),
        since: datetime | None = Query(default=None),
        limit: int = Query(default=50, ge=1, le=200),
        _user=Depends(get_current_user),
    ):
        try:
            owner_id = authenticated_owner_id(_user)
            messages = service().list_messages(
                owner_id=owner_id,
                sender_agent=sender_agent,
                recipient_agent=recipient_agent,
                message_type=message_type,
                correlation_id=correlation_id,
                status=status,
                since=since,
                limit=limit,
            )
            return {"messages": messages}
        except HTTPException:
            raise
        except Exception as exc:
            raise translate_error(exc) from exc

    @router.get("/agent-messages/{message_id}")
    async def get_message(message_id: UUID, _user=Depends(get_current_user)):
        try:
            owner_id = authenticated_owner_id(_user)
            message = service().get_message(str(message_id), owner_id=owner_id)
            if message is None:
                raise HTTPException(status_code=404, detail="Message not found")
            return message
        except HTTPException:
            raise
        except Exception as exc:
            raise translate_error(exc) from exc

    @router.post("/agent-messages/{message_id}/supersede")
    async def supersede_message(
        message_id: UUID,
        request: SupersedeMessageRequest,
        _user=Depends(get_current_user),
    ):
        try:
            owner_id = authenticated_owner_id(_user)
            message = service().supersede_message(
                str(message_id),
                owner_id=owner_id,
                superseded_by=request.superseded_by,
            )
            if message is None:
                raise HTTPException(
                    status_code=404,
                    detail="Message not found, belongs to another owner, or is already superseded",
                )
            return {"superseded": True, "message": message}
        except HTTPException:
            raise
        except Exception as exc:
            raise translate_error(exc) from exc

    return router
