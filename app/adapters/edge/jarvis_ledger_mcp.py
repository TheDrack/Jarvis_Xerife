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
