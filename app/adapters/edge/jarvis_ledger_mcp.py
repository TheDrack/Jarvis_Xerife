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
                await gateway._deny(send, 401, "Worker credential is required", scope=scope)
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
                    send,
                    401,
                    "Worker credential is invalid, expired, or revoked",
                    scope=scope,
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
    async def _deny(send, status_code: int, detail: str, scope=None) -> None:
        body = _json.dumps({"detail": detail}).encode("utf-8")
        headers = [(b"content-type", b"application/json")]
        if status_code == 401:
            # MCP authorization discovery: point the client at the
            # protected-resource metadata so connector forms without a
            # header field can start the OAuth flow instead of reading
            # the 401 as an invalid URL.
            base = _scope_base_url(scope) if scope else ""
            if base:
                challenge = (
                    'Bearer resource_metadata="'
                    f"{base}/.well-known/oauth-protected-resource/mcp/ledger"
                    f'", scope="{LEDGER_READ_CAPABILITY}"'
                )
            else:
                challenge = "Bearer"
            headers.append((b"www-authenticate", challenge.encode("latin-1")))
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


# ---------------------------------------------------------------------------
# OAuth discovery for connector forms without a header field (Grok route,
# diagnosed 27/12/2026)
#
# Some MCP clients (the Grok custom-connector form) offer only name + URL:
# no header field. They validate the URL with an unauthenticated MCP
# handshake and, per the MCP authorization spec, expect a 401 carrying
# WWW-Authenticate: Bearer resource_metadata="<url>", then RFC 9728
# protected-resource metadata, then an OAuth 2.1 authorization server.
# A bare 401 with well-known 404s is read as "invalid URL" and the form
# never offers a token field.
#
# This gateway therefore also acts as its own minimal authorization
# server, behind the same flag:
# - Discovery documents name only this resource and this issuer; they
#   leak no tool and no message.
# - /oauth/authorize is where the operator pastes the per-agent worker
#   token he generated himself. The token is validated against the
#   credential store (read grant required) and never stored: the
#   authorization code is single-use, PKCE-bound, five-minute, in-memory.
# - /oauth/token exchanges the code (PKCE verifier required) for the
#   worker token itself as the bearer access token. No new credential
#   type exists; revocation and expiry stay in the credential store.
# - Dynamic client registration is accepted for https redirect URIs so
#   connector forms can register themselves; a client_id that is itself
#   an https URL (client-id metadata document style) is also accepted.
# Reading still requires a valid credential on every MCP request: the
# discovery surface grants nothing by itself.
# ---------------------------------------------------------------------------

import base64 as _base64
import hashlib as _hashlib
import html as _html
import secrets as _secrets
import time as _time
from urllib.parse import urlencode as _urlencode

from starlette.responses import HTMLResponse as _HTMLResponse
from starlette.responses import RedirectResponse as _RedirectResponse
from starlette.routing import Route as _Route

_OAUTH_CODE_TTL_SECONDS = 300


def _request_base_url(request: Request) -> str:
    proto = request.headers.get("x-forwarded-proto", "").split(",")[0].strip()
    scheme = proto or request.url.scheme
    host = request.headers.get("host", "").strip() or request.url.netloc
    return f"{scheme}://{host}"


def _scope_base_url(scope) -> str:
    headers = {
        key.decode("latin-1").lower(): value.decode("latin-1")
        for key, value in scope.get("headers", [])
    }
    proto = headers.get("x-forwarded-proto", "").split(",")[0].strip()
    scheme = proto or scope.get("scheme", "https")
    host = headers.get("host", "").strip()
    return f"{scheme}://{host}" if host else ""


class _OAuthState:
    """In-memory client registrations and authorization codes.

    Deliberately ephemeral: a restart drops pending codes and client
    registrations, and the connector simply re-registers. Nothing here
    is a credential store.
    """

    def __init__(self):
        self.clients: dict[str, dict[str, Any]] = {}
        self.codes: dict[str, dict[str, Any]] = {}


def _pkce_matches(verifier: str, challenge: str) -> bool:
    digest = _hashlib.sha256(verifier.encode("ascii")).digest()
    computed = _base64.urlsafe_b64encode(digest).rstrip(b"=").decode("ascii")
    return _secrets.compare_digest(computed, challenge)


def _valid_redirect_uri(uri: str) -> bool:
    if uri.startswith("https://"):
        return True
    return uri.startswith("http://127.0.0.1") or uri.startswith(
        "http://localhost"
    )


# Attach OAuth behaviour to the gateway class defined above.
def _gateway_oauth_init(self) -> None:
    if not hasattr(self, "_oauth"):
        self._oauth = _OAuthState()


def _protected_resource_metadata(self, request: Request) -> JSONResponse:
    base = _request_base_url(request)
    return JSONResponse(
        {
            "resource": f"{base}/mcp/ledger",
            "authorization_servers": [base],
            "bearer_methods_supported": ["header"],
            "scopes_supported": [LEDGER_READ_CAPABILITY],
            "resource_name": "Jarvis Ledger Gateway",
        }
    )


def _authorization_server_metadata(self, request: Request) -> JSONResponse:
    base = _request_base_url(request)
    return JSONResponse(
        {
            "issuer": base,
            "authorization_endpoint": f"{base}/oauth/authorize",
            "token_endpoint": f"{base}/oauth/token",
            "registration_endpoint": f"{base}/oauth/register",
            "response_types_supported": ["code"],
            "grant_types_supported": ["authorization_code"],
            "code_challenge_methods_supported": ["S256"],
            "token_endpoint_auth_methods_supported": ["none"],
            "scopes_supported": [LEDGER_READ_CAPABILITY],
        }
    )


async def _oauth_register(self, request: Request) -> JSONResponse:
    _gateway_oauth_init(self)
    try:
        payload = await request.json()
    except Exception:
        payload = {}
    redirect_uris = [
        str(uri) for uri in (payload.get("redirect_uris") or []) if uri
    ]
    if not redirect_uris or not all(_valid_redirect_uri(u) for u in redirect_uris):
        return JSONResponse(
            {
                "error": "invalid_redirect_uri",
                "error_description": "redirect_uris must be https (or loopback http)",
            },
            status_code=400,
        )
    client_id = "jarvis-client-" + _secrets.token_urlsafe(24)
    self._oauth.clients[client_id] = {"redirect_uris": redirect_uris}
    return JSONResponse(
        {
            "client_id": client_id,
            "redirect_uris": redirect_uris,
            "grant_types": ["authorization_code"],
            "response_types": ["code"],
            "token_endpoint_auth_method": "none",
        },
        status_code=201,
    )


def _oauth_client_allowed(self, client_id: str, redirect_uri: str) -> bool:
    _gateway_oauth_init(self)
    if not _valid_redirect_uri(redirect_uri):
        return False
    registered = self._oauth.clients.get(client_id)
    if registered is not None:
        return redirect_uri in registered["redirect_uris"]
    # Client-id metadata document style: the client_id is an https URL.
    return client_id.startswith("https://")


def _authorize_form(self, params: dict, error: str = "") -> _HTMLResponse:
    hidden = "".join(
        f'<input type="hidden" name="{_html.escape(k)}" '
        f'value="{_html.escape(v)}">'
        for k, v in params.items()
        if v
    )
    error_html = (
        f'<p style="color:#c00">{_html.escape(error)}</p>' if error else ""
    )
    return _HTMLResponse(
        "<!doctype html><html lang=\"pt-BR\"><head><meta charset=\"utf-8\">"
        "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">"
        "<title>Jarvis Ledger — autorizar conector</title></head>"
        "<body style=\"font-family:sans-serif;max-width:28rem;margin:2rem auto;"
        "padding:0 1rem\">"
        "<h1>Jarvis Ledger</h1>"
        "<p>Cole o token do agente que você gerou. Ele é validado e não "
        "fica guardado nesta página; o conector recebe acesso somente "
        "leitura às mensagens desse agente.</p>"
        "<p>Formato: o token inteiro, sem espaços — com prefixo "
        "jarvisw_ ou o token_urlsafe longo gerado no Termux. Não cole "
        "o SHA-256; ele é só o hash que o servidor guarda.</p>"
        "<p>Destino após autorizar: <strong>"
        + _html.escape(params.get("redirect_uri", ""))
        + "</strong>. Se você não reconhece esse destino, feche a "
        "página sem colar o token.</p>"
        f"{error_html}"
        "<form method=\"post\" action=\"/oauth/authorize\">"
        f"{hidden}"
        "<label>Token do agente<br>"
        "<input type=\"password\" name=\"worker_token\" required "
        "autocomplete=\"off\" style=\"width:100%;padding:.6rem\"></label>"
        "<p><button type=\"submit\" style=\"padding:.6rem 1.2rem\">"
        "Autorizar</button></p></form></body></html>"
    )


async def _oauth_authorize(self, request: Request):
    _gateway_oauth_init(self)
    if request.method == "GET":
        params = dict(request.query_params)
    else:
        form = await request.form()
        params = {k: str(v) for k, v in form.items()}
    client_id = params.get("client_id", "")
    redirect_uri = params.get("redirect_uri", "")
    if params.get("response_type") != "code":
        return JSONResponse(
            {"error": "unsupported_response_type"}, status_code=400
        )
    if not client_id or not self._oauth_client_allowed(client_id, redirect_uri):
        return JSONResponse({"error": "invalid_client"}, status_code=400)
    if params.get("code_challenge_method", "S256") != "S256" or not params.get(
        "code_challenge"
    ):
        return JSONResponse(
            {"error": "invalid_request", "error_description": "PKCE S256 required"},
            status_code=400,
        )
    if request.method == "GET":
        return self._authorize_form(params)
    token = params.get("worker_token", "").strip()
    # Tolerate pasting the whole "TOKEN: ..." line printed by the
    # generation command; the label is not part of the secret.
    if token.lower().startswith("token:"):
        token = token.split(":", 1)[1].strip()
    engine = self._resolve_engine()
    if engine is None:
        return JSONResponse({"error": "temporarily_unavailable"}, status_code=503)
    try:
        principal = AgentWorkerCredentialStore(engine).authenticate(token)
    except Exception:
        logger.error("ledger-gateway oauth credential lookup failed")
        return JSONResponse({"error": "temporarily_unavailable"}, status_code=503)
    if principal is None or LEDGER_READ_CAPABILITY not in tuple(
        principal.available_tools or ()
    ):
        return self._authorize_form(
            {k: v for k, v in params.items() if k != "worker_token"},
            error="Token inválido, expirado, revogado ou sem leitura do ledger.",
        )
    code = _secrets.token_urlsafe(32)
    self._oauth.codes[_hashlib.sha256(code.encode()).hexdigest()] = {
        "client_id": client_id,
        "redirect_uri": redirect_uri,
        "code_challenge": params["code_challenge"],
        "worker_token": token,
        "agent_id": principal.agent_id,
        "expires_at": _time.time() + _OAUTH_CODE_TTL_SECONDS,
    }
    query = {"code": code}
    if params.get("state"):
        query["state"] = params["state"]
    separator = "&" if "?" in redirect_uri else "?"
    return _RedirectResponse(
        f"{redirect_uri}{separator}{_urlencode(query)}", status_code=302
    )


async def _oauth_token(self, request: Request) -> JSONResponse:
    _gateway_oauth_init(self)
    form = await request.form()
    params = {k: str(v) for k, v in form.items()}
    if params.get("grant_type") != "authorization_code":
        return JSONResponse({"error": "unsupported_grant_type"}, status_code=400)
    code = params.get("code", "")
    record = self._oauth.codes.pop(
        _hashlib.sha256(code.encode()).hexdigest(), None
    )
    if record is None or record["expires_at"] < _time.time():
        return JSONResponse({"error": "invalid_grant"}, status_code=400)
    if params.get("client_id") != record["client_id"]:
        return JSONResponse({"error": "invalid_grant"}, status_code=400)
    if params.get("redirect_uri") != record["redirect_uri"]:
        return JSONResponse({"error": "invalid_grant"}, status_code=400)
    verifier = params.get("code_verifier", "")
    if not verifier or not _pkce_matches(verifier, record["code_challenge"]):
        return JSONResponse({"error": "invalid_grant"}, status_code=400)
    logger.info("ledger-gateway oauth token issued agent=%s", record["agent_id"])
    return JSONResponse(
        {
            "access_token": record["worker_token"],
            "token_type": "Bearer",
            "scope": LEDGER_READ_CAPABILITY,
        },
        headers={"Cache-Control": "no-store"},
    )


def _oauth_routes(self):
    return [
        _Route(
            "/.well-known/oauth-protected-resource/mcp/ledger",
            lambda r: self._protected_resource_metadata(r),
            methods=["GET"],
        ),
        _Route(
            "/.well-known/oauth-protected-resource",
            lambda r: self._protected_resource_metadata(r),
            methods=["GET"],
        ),
        _Route(
            "/.well-known/oauth-authorization-server",
            lambda r: self._authorization_server_metadata(r),
            methods=["GET"],
        ),
        _Route(
            "/.well-known/openid-configuration",
            lambda r: self._authorization_server_metadata(r),
            methods=["GET"],
        ),
        _Route("/oauth/register", self._oauth_register, methods=["POST"]),
        _Route(
            "/oauth/authorize",
            self._oauth_authorize,
            methods=["GET", "POST"],
        ),
        _Route("/oauth/token", self._oauth_token, methods=["POST"]),
    ]


LedgerGateway._protected_resource_metadata = _protected_resource_metadata
LedgerGateway._authorization_server_metadata = _authorization_server_metadata
LedgerGateway._oauth_register = _oauth_register
LedgerGateway._oauth_client_allowed = _oauth_client_allowed
LedgerGateway._authorize_form = _authorize_form
LedgerGateway._oauth_authorize = _oauth_authorize
LedgerGateway._oauth_token = _oauth_token
LedgerGateway.oauth_routes = _oauth_routes
