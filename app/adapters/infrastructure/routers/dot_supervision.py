# -*- coding: utf-8 -*-
"""Supervisão do DOT: registro três lados no ledger, sem DDL novo.

Desenho aprovado pelo Comandante em 29/12/2026: cada solicitação do
DOT (ouviu, entendeu, respondeu/fez, agente declarado) sincroniza --
só com o consentimento "registro acessível ao Muse" ligado no
aparelho e texto já redigido no celular -- para o ledger existente
como TASK de ``dot-mobile`` para ``muse``, correlation
``dot-supervision-<client_record_id>``, idempotente e append-only. A
tabela ``dot_voice_records`` continua sem DDL aplicado; caminho sem
DDL vem primeiro.

- Auth é a mesma sessão mobile do voice_chat (JWT client=jarvis-mobile,
  escopo voice_chat quando presente). Nenhuma auth nova.
- Mesma flag do cérebro de voz (JARVIS_VOICE_CHAT_ENABLED): supervisão
  não nasce ligada sozinha em produção nova.
- Redação de novo no servidor (defesa em profundidade): segredo não
  entra no ledger mesmo se o cliente falhar.
- Veredito determinístico imediato (app.communication.dot.supervision)
  marca falha do agente, resposta vazia, ação sem pós-condição,
  sensível sem confirmação e divergência óbvia.
- Correção é RESULT novo do Muse na mesma correlation, com
  ``evidence.speak_text``; o celular consulta e fala a correção uma
  vez. Original nunca é editado.
- ``GET /v1/dot/supervision/signal`` é público e sem conteúdo (só
  contagem limitada e instante do registro mais novo): é o sinal que
  a vigia do Muse consulta para acordar só quando entra solicitação
  nova. Nenhum texto de conversa sai por ele.
- owner_id nulo de propósito: é o mesmo escopo em que o Muse publica
  correções pelo conector do ledger; escrita e leitura usam a mesma
  resolução, então TASK e RESULT se encontram na correlation. A
  correlation carrega o UUID do cliente, não adivinhável, e ler exige
  sessão mobile autenticada.
"""

import hashlib
import logging
import os
import re
from functools import lru_cache
from typing import Any, Callable, Dict, Optional

from fastapi import APIRouter, Header
from fastapi.responses import JSONResponse
from pydantic import BaseModel, Field

from app.adapters.infrastructure.routers.voice_chat import (
    _env_flag,
    _error,
    _principal_from_claims,
    _scope_allows,
)
from app.communication.dot.dot_voice_log import redact
from app.communication.dot.supervision import (
    OUTCOMES,
    correlation_id,
    record_content,
    supervision_verdict,
)

logger = logging.getLogger(__name__)

SENDER_AGENT = "dot-mobile"
RECIPIENT_AGENT = "muse"
_CLIENT_RECORD_ID = re.compile(r"^[A-Za-z0-9][A-Za-z0-9_\-]{7,63}$")
MAX_TEXT_CHARS = 1000


class DotRecordRequest(BaseModel):
    client_record_id: str = Field(min_length=8, max_length=64)
    heard: str = Field(default="", max_length=MAX_TEXT_CHARS)
    understood: str = Field(default="", max_length=MAX_TEXT_CHARS)
    answered: str = Field(default="", max_length=MAX_TEXT_CHARS)
    agent: str = Field(default="", max_length=64)
    outcome: str = Field(default="ok", max_length=32)
    latency_ms: Optional[int] = Field(default=None, ge=0, le=600_000)
    action_proposed: Optional[Dict[str, Any]] = None
    postcondition: Optional[str] = Field(default=None, max_length=MAX_TEXT_CHARS)
    sensitive_confirmed: bool = False


def _ledger_engine(db_adapter: Any):
    """Mesma resolução do router do ledger (ADR-008/009)."""
    from sqlalchemy import create_engine

    database_url = (
        os.getenv("JARVIS_TASK_QUEUE_DATABASE_URL") or os.getenv("DATABASE_URL") or ""
    ).strip()
    if database_url:
        if database_url.startswith("postgres://"):
            database_url = "postgresql://" + database_url[len("postgres://") :]
        if database_url.startswith("postgresql://"):
            database_url = "postgresql+psycopg2://" + database_url[len("postgresql://") :]
        return create_engine(database_url, pool_pre_ping=True)
    engine = getattr(db_adapter, "engine", None) if db_adapter else None
    if engine is not None and engine.dialect.name == "postgresql":
        return engine
    return None


def create_dot_supervision_router(
    db_adapter: Any = None,
    auth_adapter: Any = None,
    service_factory: Optional[Callable[[], Any]] = None,
    enabled: Optional[bool] = None,
) -> APIRouter:
    router = APIRouter(tags=["dot-supervision"])

    @lru_cache(maxsize=1)
    def _engine():
        return _ledger_engine(db_adapter)

    def _service():
        if service_factory is not None:
            return service_factory()
        engine = _engine()
        if engine is None:
            return None
        from app.application.services.agent_message_service import AgentMessageService

        return AgentMessageService(engine)

    def _auth() -> Any:
        if auth_adapter is not None:
            return auth_adapter
        from app.core.nexus import nexus

        return nexus.resolve("auth_adapter")

    def _principal(authorization: Optional[str]):
        token = ""
        if authorization and authorization.lower().startswith("bearer "):
            token = authorization[7:].strip()
        claims = None
        if token:
            try:
                claims = _auth().verify_token(token)
            except Exception:
                claims = None
        principal = _principal_from_claims(claims)
        if principal is None or not _scope_allows(claims):
            return None
        return principal

    def _is_enabled() -> bool:
        return enabled if enabled is not None else _env_flag("JARVIS_VOICE_CHAT_ENABLED")

    @router.post("/v1/dot/supervision/records")
    async def publish_record(
        body: DotRecordRequest,
        authorization: Optional[str] = Header(default=None),
    ) -> JSONResponse:
        if _principal(authorization) is None:
            return _error(401, "nao_autenticado", "Não consegui confirmar quem está falando comigo.", False)
        if not _is_enabled():
            return _error(503, "dot_supervision_desativado", "Supervisão do DOT desativada.", False)
        if not _CLIENT_RECORD_ID.fullmatch(body.client_record_id):
            return _error(422, "client_record_id_invalido", "Registro inválido.", False)
        outcome = body.outcome.strip().lower()
        if outcome not in OUTCOMES:
            return _error(422, "outcome_invalido", "Registro inválido.", False)
        if body.action_proposed is not None:
            import json as _json

            if len(_json.dumps(body.action_proposed, default=str)) > 2000:
                return _error(422, "acao_grande_demais", "Registro inválido.", False)
        service = _service()
        if service is None:
            return _error(503, "ledger_indisponivel", "Ledger indisponível agora.", True)

        # Redação no servidor também: o cliente já redige, mas segredo
        # não entra no ledger por falha de um lado só.
        record = {
            "client_record_id": body.client_record_id,
            "heard": redact(body.heard.strip()),
            "understood": redact(body.understood.strip()),
            "answered": redact(body.answered.strip()),
            "agent": body.agent.strip()[:64],
            "outcome": outcome,
            "latency_ms": body.latency_ms,
            "action_proposed": body.action_proposed,
            "postcondition": redact(body.postcondition.strip()) if body.postcondition else None,
            "sensitive_confirmed": body.sensitive_confirmed,
        }
        verdict = supervision_verdict(record)
        corr = correlation_id(body.client_record_id)
        try:
            row = service.publish_message(
                SENDER_AGENT,
                "TASK",
                record_content(record, verdict),
                recipient_agent=RECIPIENT_AGENT,
                evidence={"dot_record": record, "verdict": verdict},
                correlation_id=corr,
                idempotency_key=corr,
                created_by=SENDER_AGENT,
                owner_id=None,
            )
        except Exception as exc:
            # Sem conteúdo no log: só classe da falha e veredito.
            # Publish cego (nem ok nem falha logados) foi o que
            # deixou a supervisão sem diagnóstico em 29/12/2026.
            logger.warning(
                "dot_supervision publish falhou classe=%s veredito=%s",
                type(exc).__name__,
                verdict.get("status"),
            )
            return _error(503, "ledger_indisponivel", "Não consegui registrar agora.", True)
        logger.info(
            "dot_supervision publish ok veredito=%s flags=%s",
            verdict.get("status"),
            ",".join(verdict.get("flags") or []),
        )
        return JSONResponse(
            status_code=200,
            content={
                "accepted": True,
                "correlation_id": corr,
                "message_id": str(row.get("message_id")),
                "verdict": verdict,
            },
        )

    @router.get("/v1/dot/supervision/records/{client_record_id}")
    async def read_correction(
        client_record_id: str,
        authorization: Optional[str] = Header(default=None),
    ) -> JSONResponse:
        if _principal(authorization) is None:
            return _error(401, "nao_autenticado", "Não consegui confirmar quem está falando comigo.", False)
        if not _CLIENT_RECORD_ID.fullmatch(client_record_id):
            return _error(422, "client_record_id_invalido", "Registro inválido.", False)
        service = _service()
        if service is None:
            return _error(503, "ledger_indisponivel", "Ledger indisponível agora.", True)
        corr = correlation_id(client_record_id)
        try:
            rows = service.list_messages(
                owner_id=None, correlation_id=corr, limit=20
            )
        except Exception as exc:
            logger.warning("dot_supervision read falhou (%s)", type(exc).__name__)
            return _error(503, "ledger_indisponivel", "Não consegui consultar agora.", True)
        for row in rows:
            if row.get("sender_agent") != RECIPIENT_AGENT:
                continue
            if str(row.get("message_type") or "").upper() != "RESULT":
                continue
            evidence = row.get("evidence") or {}
            speak_text = str(evidence.get("speak_text") or "").strip()
            return JSONResponse(
                status_code=200,
                content={
                    "status": "corrected" if speak_text else "reviewed",
                    "correlation_id": corr,
                    "speak_text": speak_text or None,
                    "verdict": evidence.get("verdict"),
                },
            )
        return JSONResponse(
            status_code=200,
            content={"status": "pending", "correlation_id": corr, "speak_text": None},
        )

    @router.get("/v1/dot/supervision/signal")
    async def signal() -> JSONResponse:
        """Sinal público sem conteúdo para a vigia do Muse."""
        service = _service()
        if service is None:
            return JSONResponse(status_code=200, content={"count": 0, "latest_at": None, "latest_hash": None})
        try:
            rows = service.list_messages(
                owner_id=None, sender_agent=SENDER_AGENT, message_type="TASK", limit=200
            )
        except Exception:
            return JSONResponse(status_code=200, content={"count": 0, "latest_at": None, "latest_hash": None})
        latest_at = None
        latest_hash = None
        if rows:
            latest = rows[-1]
            created = latest.get("created_at")
            latest_at = created.isoformat() if hasattr(created, "isoformat") else str(created)
            latest_hash = hashlib.sha256(
                str(latest.get("correlation_id") or "").encode("utf-8")
            ).hexdigest()[:16]
        return JSONResponse(
            status_code=200,
            content={
                "count": len(rows),
                "count_capped": len(rows) >= 200,
                "latest_at": latest_at,
                "latest_hash": latest_hash,
            },
        )

    return router
