"""Thin MCP layer over the inter-agent message ledger (ADR-010, Fase 2).

This server translates MCP tools into calls to AgentMessageService. It
owns no database and no ledger of its own: the service and the Postgres
table from ADR-009 are the only store, and the HTTP endpoints in
/app/adapters/infrastructure/routers/agent_messages.py are the same API
exposed over HTTP.

One server instance serves ONE agent. The agent is fixed at startup from
its worker token (JARVIS_TASK_QUEUE_WORKER_TOKEN_<AGENT_ID> or
JARVIS_LEDGER_WORKER_TOKEN): the token is authenticated once against
AgentWorkerCredentialStore, the agent_id is taken from the principal, and
every tool call runs as that agent. There is no sender_agent parameter
on any tool. A token without agent_message.read cannot list or get; a
token without agent_message.publish cannot publish or supersede.

Only tools with a real backend are exposed: jarvis_message_publish,
jarvis_message_list, jarvis_message_get, jarvis_message_supersede.
jarvis_project_status, jarvis_context_search/read, jarvis_events_subscribe
and jarvis_task_list/update are deliberately NOT exposed: no verified
backend exists for them in this phase (see ADR-010).

Transport: Streamable HTTP on loopback only, like jarvis_android_mcp.
This is NOT the OpenAI tunnel for the Android MCP (profile
jarvis-android, Termux 127.0.0.1:8765): that integration serves OpenAI
clients on the phone. This server serves ledger clients wherever the API
runs. Muse, in this environment, has no MCP client: its path in Rota A
is HTTP directly (LedgerHttpClient) and GitHub. ChatGPT reaches this
server through its own MCP app only if the deployment exposes this
Streamable HTTP endpoint with bearer auth; see ADR-010.
"""
from __future__ import annotations

import contextlib
import logging
import os
from typing import Any

import uvicorn
from mcp.server.fastmcp import FastMCP
from sqlalchemy import create_engine
from starlette.applications import Starlette
from starlette.requests import Request
from starlette.responses import JSONResponse
from starlette.routing import Mount, Route

from app.adapters.infrastructure.agent_worker_credentials import (
    AgentWorkerCredentialStore,
    worker_token_env_name,
)
from app.application.services.agent_message_service import AgentMessageService
from app.multiagent.ledger_client import LedgerAgentClient

logger = logging.getLogger(__name__)

LEDGER_MCP_TOOLS = (
    "jarvis_message_publish",
    "jarvis_message_list",
    "jarvis_message_get",
    "jarvis_message_supersede",
)


def _database_url() -> str | None:
    url = os.getenv("JARVIS_TASK_QUEUE_DATABASE_URL") or os.getenv("DATABASE_URL")
    if not url:
        return None
    if url.startswith("postgres://"):
        url = "postgresql://" + url[len("postgres://"):]
    if url.startswith("postgresql://"):
        url = "postgresql+psycopg2://" + url[len("postgresql://"):]
    return url


def _resolve_ledger_owner() -> str:
    owner_id = os.getenv("JARVIS_LEDGER_WORKER_OWNER_ID", "").strip()
    if not owner_id:
        raise RuntimeError(
            "JARVIS_LEDGER_WORKER_OWNER_ID must be configured with the "
            "deployment owner id before starting the ledger MCP server"
        )
    return owner_id


def create_ledger_client(
    *,
    agent_id: str,
    worker_token: str,
    engine=None,
    database_url: str | None = None,
) -> LedgerAgentClient:
    """Authenticate a worker token and bind a LedgerAgentClient to it.

    The agent_id must match the token's principal; the capabilities come
    from the server-stored grant, never from the caller.
    """
    token = str(worker_token or "").strip()
    if not token:
        raise ValueError("a worker token is required")
    if engine is None:
        url = database_url or _database_url()
        if not url:
            raise ValueError(
                "JARVIS_TASK_QUEUE_DATABASE_URL or DATABASE_URL is required"
            )
        engine = create_engine(url, pool_pre_ping=True, pool_recycle=300)
    principal = AgentWorkerCredentialStore(engine).authenticate(token)
    if principal is None:
        raise ValueError("Worker credential is invalid, expired, or revoked")
    if str(principal.agent_id) != str(agent_id).strip():
        raise ValueError("Worker credential is not authorized for this agent")
    return LedgerAgentClient(
        AgentMessageService(engine),
        agent_id=principal.agent_id,
        owner_id=_resolve_ledger_owner(),
        capabilities=tuple(principal.available_tools),
    )


def create_ledger_mcp_server(
    *,
    agent_id: str,
    worker_token: str,
    engine=None,
    database_url: str | None = None,
) -> FastMCP:
    """Build the per-agent FastMCP server over the shared ledger."""
    client = create_ledger_client(
        agent_id=agent_id, worker_token=worker_token, engine=engine, database_url=database_url
    )
    mcp = FastMCP(
        "Jarvis Ledger",
        instructions=(
            "Append-only inter-agent message ledger (ADR-009/010). "
            "All tools run as the agent authenticated at startup; "
            "sender_agent is never a tool parameter. "
            "Poll jarvis_message_list with the returned next_cursor to "
            "resume after a disconnect without loss or duplication."
        ),
    )

    @mcp.tool()
    def jarvis_message_publish(
        message_type: str,
        content: str,
        recipient_agent: str | None = None,
        project: str = "jarvis_xerife",
        evidence: dict[str, Any] | None = None,
        correlation_id: str | None = None,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        """Publish a message to the ledger as the authenticated agent."""
        return client.publish(
            message_type,
            content,
            recipient_agent=recipient_agent,
            project=project,
            evidence=evidence,
            correlation_id=correlation_id,
            idempotency_key=idempotency_key,
        )

    @mcp.tool()
    def jarvis_message_list(
        cursor: str | None = None,
        limit: int = 50,
        message_type: str | None = None,
        correlation_id: str | None = None,
        status: str | None = None,
    ) -> dict[str, Any]:
        """List messages visible to the authenticated agent, paged by cursor."""
        return client.list_page(
            cursor=cursor,
            limit=limit,
            message_type=message_type,
            correlation_id=correlation_id,
            status=status,
        )

    @mcp.tool()
    def jarvis_message_get(message_id: str) -> dict[str, Any] | None:
        """Read one message visible to the authenticated agent."""
        return client.get(message_id)

    @mcp.tool()
    def jarvis_message_supersede(
        message_id: str, superseded_by: str | None = None
    ) -> dict[str, Any] | None:
        """Mark one of the agent's own messages superseded, keeping its content."""
        return client.supersede(message_id, superseded_by=superseded_by)

    return mcp


def create_ledger_mcp_app(
    *,
    agent_id: str,
    worker_token: str,
    engine=None,
    database_url: str | None = None,
) -> Starlette:
    mcp = create_ledger_mcp_server(
        agent_id=agent_id, worker_token=worker_token, engine=engine, database_url=database_url
    )

    async def healthz(_request: Request) -> JSONResponse:
        return JSONResponse({"status": "live", "service": "jarvis-ledger-mcp"})

    async def readyz(_request: Request) -> JSONResponse:
        return JSONResponse({"status": "ready", "service": "jarvis-ledger-mcp"})

    @contextlib.asynccontextmanager
    async def lifespan(_app: Starlette):
        async with mcp.session_manager.run():
            yield

    return Starlette(
        routes=[
            Route("/healthz", healthz, methods=["GET"]),
            Route("/readyz", readyz, methods=["GET"]),
            Mount("/", app=mcp.streamable_http_app()),
        ],
        lifespan=lifespan,
    )


def main() -> None:
    host = os.environ.get("JARVIS_LEDGER_MCP_HOST", "127.0.0.1").strip()
    if host not in {"127.0.0.1", "localhost", "::1"}:
        raise RuntimeError("Jarvis ledger MCP must bind to loopback only.")
    try:
        port = int(os.environ.get("JARVIS_LEDGER_MCP_PORT", "8766"))
    except ValueError as exc:
        raise RuntimeError("JARVIS_LEDGER_MCP_PORT must be an integer.") from exc
    if not 1 <= port <= 65535:
        raise RuntimeError("JARVIS_LEDGER_MCP_PORT must be between 1 and 65535.")
    agent_id = os.environ.get("JARVIS_LEDGER_AGENT_ID", "").strip()
    if not agent_id:
        raise RuntimeError("JARVIS_LEDGER_AGENT_ID must be set (e.g. muse or chatgpt).")
    worker_token = os.environ.get("JARVIS_LEDGER_WORKER_TOKEN", "").strip() or os.environ.get(
        worker_token_env_name(agent_id), ""
    ).strip()
    if not worker_token:
        raise RuntimeError(
            "A worker token is required: set JARVIS_LEDGER_WORKER_TOKEN or "
            f"{worker_token_env_name(agent_id)}."
        )
    app = create_ledger_mcp_app(agent_id=agent_id, worker_token=worker_token)
    logger.info("Jarvis ledger MCP starting for agent %s on %s:%s", agent_id, host, port)
    uvicorn.run(app, host=host, port=port, log_level="info", access_log=False)


if __name__ == "__main__":
    main()


# ---------------------------------------------------------------------------
# Public gateway (Claude ledger route, approved 27/12/2026)
#
# The per-agent server above binds loopback and fixes one agent at
# startup. A remote MCP client (Claude as a custom connector) cannot use
# that shape: it connects to the public API service and presents its own
# worker token per request. This gateway is that shape, mounted by
# api_server at /mcp/ledger ONLY when JARVIS_LEDGER_MCP_GATEWAY_ENABLED
# is truthy (default off; enabling it in production and issuing the
# token are operator gates).
#
# Boundaries, all fail-closed:
# - No token, an invalid/expired/revoked token, or a token without
#   agent_message.read never reaches a tool (401/403 before MCP).
# - Initial scope is READ-ONLY by construction: only list/get tools are
#   exposed, and the client is built with the read capability alone, so
#   even a token that also carries agent_message.publish cannot publish
#   or supersede through this gateway. Receipt writing is a later slice,
#   after this route is proven.
# - Identity comes from the credential principal, never from tool
#   arguments. Visibility is the service's visible_to_agent rule.
# - Only the token hash exists server-side (AgentWorkerCredentialStore);
#   the audit log records agent/credential/tool, never the token.
# ---------------------------------------------------------------------------

import contextvars
import json as _json

from app.adapters.infrastructure.agent_worker_credentials import (
    LEDGER_READ_CAPABILITY,
)

GATEWAY_FLAG_ENV = "JARVIS_LEDGER_MCP_GATEWAY_ENABLED"
GATEWAY_READ_TOOLS = ("jarvis_message_list", "jarvis_message_get")

_gateway_principal: contextvars.ContextVar = contextvars.ContextVar(
    "jarvis_ledger_gateway_principal", default=None
)


def ledger_gateway_enabled(env: dict | None = None) -> bool:
    source = os.environ if env is None else env
    return str(source.get(GATEWAY_FLAG_ENV, "")).strip().lower() in {
        "1",
        "true",
        "yes",
        "on",
    }


class LedgerGateway:
    """Stateless MCP gateway over the ledger, authenticated per request."""

    def __init__(self, *, engine=None, database_url: str | None = None, owner_id: str | None = None):
        self._engine = engine
        self._database_url = database_url
        self._owner_id = (owner_id or "").strip() or None
        try:
            from mcp.server.transport_security import TransportSecuritySettings

            # Public host: DNS-rebinding host allowlists are a loopback
            # control; here the per-request worker token is the boundary.
            transport_security = TransportSecuritySettings(
                enable_dns_rebinding_protection=False
            )
        except Exception:  # pragma: no cover - older SDK without the setting
            transport_security = None
        self.mcp = FastMCP(
            "Jarvis Ledger Gateway",
            instructions=(
                "Read-only view of the append-only inter-agent message "
                "ledger (ADR-009/010). Tools run as the agent whose "
                "worker token authenticated this request; identity is "
                "never a tool parameter. Poll jarvis_message_list with "
                "the returned next_cursor to resume without loss or "
                "duplication. Publishing is not available on this route."
            ),
            stateless_http=True,
            json_response=True,
            streamable_http_path="/",
            transport_security=transport_security,
        )
        self._register_tools()
        self.app = self._auth_middleware(self.mcp.streamable_http_app())

    # -- plumbing ------------------------------------------------------
    def _resolve_engine(self):
        if self._engine is None:
            url = self._database_url or _database_url()
            if url:
                self._engine = create_engine(url, pool_pre_ping=True, pool_recycle=300)
        return self._engine

    def _resolve_owner(self) -> str | None:
        return self._owner_id or os.getenv("JARVIS_LEDGER_WORKER_OWNER_ID", "").strip() or None

    @contextlib.asynccontextmanager
    async def lifespan(self):
        async with self.mcp.session_manager.run():
            yield

    def _client(self) -> LedgerAgentClient:
        principal = _gateway_principal.get()
        if principal is None:  # pragma: no cover - middleware guarantees it
            raise PermissionError("gateway request was not authenticated")
        return LedgerAgentClient(
            AgentMessageService(self._resolve_engine()),
            agent_id=principal.agent_id,
            owner_id=self._resolve_owner(),
            # Read-only by construction, whatever else the token grants.
            capabilities=(LEDGER_READ_CAPABILITY,),
        )

    def _register_tools(self) -> None:
        @self.mcp.tool()
        def jarvis_message_list(
            cursor: str | None = None,
            limit: int = 50,
            message_type: str | None = None,
            correlation_id: str | None = None,
            status: str | None = None,
        ) -> dict[str, Any]:
            """List messages visible to the authenticated agent, paged by cursor."""
            principal = _gateway_principal.get()
            logger.info(
                "ledger-gateway list agent=%s credential=%s",
                getattr(principal, "agent_id", "-"),
                getattr(principal, "credential_id", "-"),
            )
            return self._client().list_page(
                cursor=cursor,
                limit=limit,
                message_type=message_type,
                correlation_id=correlation_id,
                status=status,
            )

        @self.mcp.tool()
        def jarvis_message_get(message_id: str) -> dict[str, Any] | None:
            """Read one message visible to the authenticated agent."""
            principal = _gateway_principal.get()
            logger.info(
                "ledger-gateway get agent=%s credential=%s message=%s",
                getattr(principal, "agent_id", "-"),
                getattr(principal, "credential_id", "-"),
                message_id,
            )
            return self._client().get(message_id)

    # -- auth boundary ---------------------------------------------------
    def _auth_middleware(self, inner):
        gateway = self

        async def app(scope, receive, send):
            if scope.get("type") != "http":
                await inner(scope, receive, send)
                return
            headers = {
                key.decode("latin-1").lower(): value.decode("latin-1")
                for key, value in scope.get("headers", [])
            }
            token = headers.get("x-jarvis-worker-token", "").strip()
            if not token:
                authorization = headers.get("authorization", "")
                if authorization.lower().startswith("bearer "):
                    token = authorization[7:].strip()
            if not token:
                await gateway._deny(send, 401, "Worker credential is required")
                return
            engine = gateway._resolve_engine()
            if engine is None:
                await gateway._deny(send, 503, "Ledger gateway is not configured")
                return
            # No configured owner is not a misconfiguration: messages
            # published via PostgREST carry owner_id NULL, so an absent
            # JARVIS_LEDGER_WORKER_OWNER_ID scopes reads to owner_id
            # IS NULL and visible_to_agent remains the isolation rule.
            # Authentication still runs first, so an invalid token is
            # 401 here, never 503.
            try:
                principal = AgentWorkerCredentialStore(engine).authenticate(token)
            except Exception:
                logger.error("ledger-gateway credential lookup failed")
                await gateway._deny(send, 503, "Worker credential registry is unavailable")
                return
            if principal is None:
                await gateway._deny(
                    send, 401, "Worker credential is invalid, expired, or revoked"
                )
                return
            if LEDGER_READ_CAPABILITY not in tuple(principal.available_tools or ()):
                await gateway._deny(
                    send, 403, f"Worker credential does not grant {LEDGER_READ_CAPABILITY}"
                )
                return
            reset = _gateway_principal.set(principal)
            try:
                await inner(scope, receive, send)
            finally:
                _gateway_principal.reset(reset)

        return app

    @staticmethod
    async def _deny(send, status_code: int, detail: str) -> None:
        body = _json.dumps({"detail": detail}).encode("utf-8")
        headers = [(b"content-type", b"application/json")]
        if status_code == 401:
            headers.append((b"www-authenticate", b"Bearer"))
        await send(
            {
                "type": "http.response.start",
                "status": status_code,
                "headers": headers,
            }
        )
        await send({"type": "http.response.body", "body": body})


def create_ledger_gateway(**kwargs) -> LedgerGateway:
    return LedgerGateway(**kwargs)
