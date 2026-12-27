"""Server-side worker credentials for authenticated task-queue access.

Only token hashes are persisted. Capability grants are provisioned by a
trusted operator and never accepted from worker heartbeat payloads.
"""
from __future__ import annotations

import hashlib
import json
import re
import secrets
from dataclasses import dataclass
from datetime import datetime, timedelta, timezone
from typing import Any
from uuid import uuid4

from sqlalchemy import text

WORKER_TOKEN_PREFIX = "jarvisw_"
# Fase 2 (ADR-010): ledger grants are opt-in per credential. Existing
# tokens keep exactly the capabilities persisted in the database;
# expanding this allowlist never rewrites a stored grant.
SUPPORTED_WORKER_CAPABILITIES = frozenset(
    {"text_reasoning", "agent_message.publish", "agent_message.read",
     "intelligence.world_model.read"}
)
LEDGER_PUBLISH_CAPABILITY = "agent_message.publish"
LEDGER_READ_CAPABILITY = "agent_message.read"
WORLD_MODEL_READ_CAPABILITY = "intelligence.world_model.read"
SUPPORTED_WORKER_MODEL_PROVIDERS = frozenset({
    "groq",
    "venice",
    "freellmapi",
    "openai",
    "gemini",
    "xai",
    "qwen",
    "android_app:chatgpt",
    "android_app:claude",
    "android_app:gemini",
    "android_app:grok",
    "android_app:qwen",
})


def worker_token_env_name(agent_id: str) -> str:
    """Return the dedicated secret variable name for one stable agent ID."""
    normalized = re.sub(r"[^A-Za-z0-9]+", "_", str(agent_id).strip()).strip("_").upper()
    if not normalized:
        raise ValueError("agent_id must contain at least one alphanumeric character")
    return f"JARVIS_TASK_QUEUE_WORKER_TOKEN_{normalized}"


@dataclass(frozen=True)
class AgentWorkerPrincipal:
    credential_id: str
    agent_id: str
    principal_id: str
    available_tools: tuple[str, ...]
    model_provider: str = "unknown"


class AgentWorkerCredentialStore:
    """Issue, authenticate, and revoke per-agent opaque credentials."""

    def __init__(self, engine: Any) -> None:
        if engine is None:
            raise ValueError("a database engine is required")
        self.engine = engine
        self._schema = (
            "public."
            if getattr(getattr(engine, "dialect", None), "name", None) == "postgresql"
            else ""
        )

    @staticmethod
    def _token_hash(token: str) -> str:
        return hashlib.sha256(token.encode("utf-8")).hexdigest()

    @staticmethod
    def _token_format_ok(token: str) -> bool:
        """Accept issued tokens and operator-generated hash-only tokens.

        Tokens minted by ``issue()`` carry the ``jarvisw_`` prefix.
        Operator-generated tokens (the operator generates the secret on
        his own device and only the SHA-256 hash reaches the server,
        as for the Claude/Grok ledger credentials) have no prefix:
        they are ``secrets.token_urlsafe(48)`` output. Rejecting them
        on prefix alone made a correctly stored credential
        unauthenticatable (diagnosed 27/12/2026). The hash lookup is
        exact either way; the format gate only requires high-entropy
        shape: urlsafe charset and at least 43 characters (~256 bits
        when generated as instructed).
        """
        if not isinstance(token, str) or not 32 <= len(token) <= 256:
            return False
        if token.startswith(WORKER_TOKEN_PREFIX):
            return True
        return len(token) >= 43 and re.fullmatch(r"[A-Za-z0-9_-]+", token) is not None

    @staticmethod
    def _normalize_capabilities(capabilities: list[str] | tuple[str, ...]) -> tuple[str, ...]:
        if isinstance(capabilities, str) or not isinstance(capabilities, (list, tuple)):
            raise ValueError("available_tools must be a sequence of capability strings")
        if any(not isinstance(item, str) for item in capabilities):
            raise ValueError("available_tools must contain only strings")
        normalized = tuple(sorted({item.strip() for item in capabilities if item.strip()}))
        unsupported = sorted(set(normalized) - SUPPORTED_WORKER_CAPABILITIES)
        if unsupported:
            raise ValueError(f"unsupported worker capabilities: {', '.join(unsupported)}")
        return normalized

    def issue(
        self,
        *,
        agent_id: str,
        principal_id: str,
        available_tools: list[str] | tuple[str, ...],
        expires_at: datetime,
        model_provider: str | None = None,
    ) -> str:
        """Create an agent registration and return a one-time bearer token."""
        normalized_agent = agent_id.strip()
        normalized_principal = principal_id.strip()
        if not normalized_agent or len(normalized_agent) > 200:
            raise ValueError("agent_id must contain 1 to 200 characters")
        if not normalized_principal or len(normalized_principal) > 200:
            raise ValueError("principal_id must contain 1 to 200 characters")
        if expires_at.tzinfo is None or expires_at.utcoffset() is None:
            raise ValueError("expires_at must be timezone-aware")
        now = datetime.now(timezone.utc)
        normalized_expiry = expires_at.astimezone(timezone.utc)
        if normalized_expiry <= now:
            raise ValueError("expires_at must be in the future")
        if normalized_expiry > now + timedelta(days=90):
            raise ValueError("worker credentials cannot live longer than 90 days")

        capabilities = self._normalize_capabilities(available_tools)
        normalized_provider = (model_provider or "").strip().lower() or None
        if (
            normalized_provider is not None
            and normalized_provider not in SUPPORTED_WORKER_MODEL_PROVIDERS
        ):
            raise ValueError(f"unsupported worker model provider: {normalized_provider}")
        token = WORKER_TOKEN_PREFIX + secrets.token_urlsafe(48)
        credential_id = str(uuid4())
        credential_id_expression = (
            "CAST(:credential_id AS uuid)" if self._schema else ":credential_id"
        )
        capabilities_json = json.dumps(capabilities, separators=(",", ":"))
        capabilities_expression = (
            "CAST(:available_tools AS jsonb)"
            if self._schema
            else ":available_tools"
        )
        agents_table = f"{self._schema}jarvis_agents"
        credentials_table = f"{self._schema}jarvis_agent_credentials"

        with self.engine.begin() as connection:
            connection.execute(
                text(f"""
                    INSERT INTO {agents_table} (agent_id, runtime_version, status, model_provider)
                    VALUES (:agent_id, 'provisioned', 'offline', :initial_model_provider)
                    ON CONFLICT (agent_id) DO NOTHING
                """),
                {
                    "agent_id": normalized_agent,
                    "initial_model_provider": normalized_provider or "unknown",
                },
            )
            # Serialize provisioning/revocation for this agent. The lock is
            # scoped to one registry row, not the global credential table.
            lock_suffix = " FOR UPDATE" if self._schema else ""
            connection.execute(
                text(f"SELECT agent_id FROM {agents_table} WHERE agent_id = :agent_id{lock_suffix}"),
                {"agent_id": normalized_agent},
            )
            # Issuing a replacement rotates the agent identity atomically.
            connection.execute(
                text(f"""
                    UPDATE {credentials_table}
                       SET revoked_at = :now
                     WHERE agent_id = :agent_id
                       AND revoked_at IS NULL
                """),
                {"agent_id": normalized_agent, "now": now},
            )
            connection.execute(
                text(f"""
                    INSERT INTO {credentials_table} (
                        credential_id, agent_id, principal_id, token_hash,
                        available_tools, created_at, expires_at
                    ) VALUES (
                        {credential_id_expression}, :agent_id, :principal_id, :token_hash,
                        {capabilities_expression}, :created_at, :expires_at
                    )
                """),
                {
                    "credential_id": credential_id,
                    "agent_id": normalized_agent,
                    "principal_id": normalized_principal,
                    "token_hash": self._token_hash(token),
                    "available_tools": capabilities_json,
                    "created_at": now,
                    "expires_at": normalized_expiry,
                },
            )
            # Never leave capabilities from a legacy/self-reported heartbeat
            # active while a newly provisioned credential is waiting to connect.
            connection.execute(
                text(f"""
                    UPDATE {agents_table}
                       SET available_tools = {capabilities_expression},
                           status = 'offline',
                           model_provider = CASE
                               WHEN :model_provider IS NULL THEN model_provider
                               ELSE :model_provider
                           END,
                           updated_at = :now
                     WHERE agent_id = :agent_id
                """),
                {
                    "available_tools": capabilities_json,
                    "agent_id": normalized_agent,
                    "model_provider": normalized_provider,
                    "now": now,
                },
            )
        return token

    def authenticate(self, token: str) -> AgentWorkerPrincipal | None:
        """Resolve a bearer token to its immutable, server-stored principal."""
        if not self._token_format_ok(token):
            return None

        now = datetime.now(timezone.utc)
        token_hash = self._token_hash(token)
        credentials_table = f"{self._schema}jarvis_agent_credentials"
        agents_table = f"{self._schema}jarvis_agents"
        with self.engine.begin() as connection:
            row = connection.execute(
                text(f"""
                    SELECT credential.credential_id, credential.agent_id,
                           credential.principal_id, credential.available_tools,
                           COALESCE(agent.model_provider, 'unknown') AS model_provider
                      FROM {credentials_table} AS credential
                      JOIN {agents_table} AS agent ON agent.agent_id = credential.agent_id
                     WHERE credential.token_hash = :token_hash
                       AND credential.revoked_at IS NULL
                       AND credential.expires_at > :now
                     LIMIT 1
                """),
                {"token_hash": token_hash, "now": now},
            ).mappings().first()
            if row is None:
                return None

            updated = connection.execute(
                text(f"""
                    UPDATE {credentials_table}
                       SET last_used_at = :now
                     WHERE credential_id = :credential_id
                       AND revoked_at IS NULL
                       AND expires_at > :now
                """),
                {"credential_id": row["credential_id"], "now": now},
            )
            if updated.rowcount != 1:
                return None

        raw_tools = row["available_tools"]
        if isinstance(raw_tools, str):
            try:
                raw_tools = json.loads(raw_tools)
            except (TypeError, ValueError):
                return None
        if not isinstance(raw_tools, (list, tuple)) or any(
            not isinstance(item, str) for item in raw_tools
        ):
            return None
        try:
            capabilities = self._normalize_capabilities(raw_tools)
        except ValueError:
            return None
        return AgentWorkerPrincipal(
            credential_id=str(row["credential_id"]),
            agent_id=str(row["agent_id"]),
            principal_id=str(row["principal_id"]),
            available_tools=capabilities,
            model_provider=(
                str(row.get("model_provider") or "unknown").strip().lower() or "unknown"
            ),
        )

    def set_model_provider(self, agent_id: str, model_provider: str) -> None:
        """Change an agent's trusted provider binding without rotating its token."""
        normalized_agent = agent_id.strip() if isinstance(agent_id, str) else ""
        normalized_provider = model_provider.strip().lower() if isinstance(model_provider, str) else ""
        if not normalized_agent:
            raise ValueError("agent_id must not be empty")
        if normalized_provider not in SUPPORTED_WORKER_MODEL_PROVIDERS:
            raise ValueError(f"unsupported worker model provider: {normalized_provider}")
        agents_table = f"{self._schema}jarvis_agents"
        lock_suffix = " FOR UPDATE" if self._schema else ""
        now = datetime.now(timezone.utc)
        with self.engine.begin() as connection:
            registered = connection.execute(
                text(f"SELECT agent_id FROM {agents_table} WHERE agent_id = :agent_id{lock_suffix}"),
                {"agent_id": normalized_agent},
            ).first()
            if registered is None:
                raise ValueError(f"worker agent is not registered: {normalized_agent}")
            updated = connection.execute(
                text(f"""
                    UPDATE {agents_table}
                       SET model_provider = :model_provider,
                           updated_at = :now
                     WHERE agent_id = :agent_id
                """),
                {"agent_id": normalized_agent, "model_provider": normalized_provider, "now": now},
            )
            if updated.rowcount != 1:
                raise RuntimeError("worker model provider update did not affect exactly one agent")

    def revoke_agent(self, agent_id: str) -> int:
        """Revoke every active credential for one agent without affecting others."""
        normalized_agent = agent_id.strip()
        if not normalized_agent:
            raise ValueError("agent_id must not be empty")
        now = datetime.now(timezone.utc)
        credentials_table = f"{self._schema}jarvis_agent_credentials"
        with self.engine.begin() as connection:
            agents_table = f"{self._schema}jarvis_agents"
            lock_suffix = " FOR UPDATE" if self._schema else ""
            connection.execute(
                text(f"SELECT agent_id FROM {agents_table} WHERE agent_id = :agent_id{lock_suffix}"),
                {"agent_id": normalized_agent},
            )
            result = connection.execute(
                text(f"""
                    UPDATE {credentials_table}
                       SET revoked_at = :now
                     WHERE agent_id = :agent_id
                       AND revoked_at IS NULL
                """),
                {"agent_id": normalized_agent, "now": now},
            )
            revoked_count = int(result.rowcount or 0)
            if revoked_count:
                empty_tools_expression = "CAST(:empty_tools AS jsonb)" if self._schema else ":empty_tools"
                connection.execute(
                    text(f"""
                        UPDATE {agents_table}
                           SET available_tools = {empty_tools_expression},
                               status = 'offline',
                               updated_at = :now
                         WHERE agent_id = :agent_id
                    """),
                    {
                        "agent_id": normalized_agent,
                        "empty_tools": "[]",
                        "now": now,
                    },
                )
        return revoked_count
