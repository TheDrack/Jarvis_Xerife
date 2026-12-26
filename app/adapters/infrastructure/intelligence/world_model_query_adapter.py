"""Tool adapter exposing the World Model memory to authorized agents.

This is the dispatcher-facing consumer of WorldModelQueryService
(C1, ADR-007 section 11.7). The tool arguments deliberately carry no
principal, scope or source grant: identity comes only from the host
composition. By default the TrustedScopeContext is issued per call
from server-side environment configuration (the host grant):

- JARVIS_WORLD_MODEL_QUERY_PRINCIPAL_ID (required): internal principal
  the host authorizes to read the World Model;
- JARVIS_WORLD_MODEL_QUERY_SOURCES (required): comma-separated source
  allowlist granted to that principal;
- JARVIS_WORLD_MODEL_QUERY_SCOPE_CLASS / _SCOPE_ID: exact scope the
  principal may read (default: the global scope);
- JARVIS_WORLD_MODEL_QUERY_POLICY_ID / _POLICY_VERSION: policy binding
  (defaults jarvis.world-model-query / v1).

Without the required host grant the adapter fails closed before any
repository read. Scope is only the exact filter; authorization is the
host-issued principal plus the dispatcher's own authorization policy
(capability intelligence.world_model.read), never caller input.
"""

from __future__ import annotations

import os
from datetime import datetime, timedelta, timezone
from typing import Any, Callable

from app.application.services.world_model_query import (
    WorldModelQueryService,
    build_world_model_query_service,
)
from app.domain.intelligence.source_scope_policy import (
    ScopeClass,
    ScopeReference,
    TrustedScopeContext,
)

_MAX_LIMIT = 100
_CONTEXT_TTL = timedelta(minutes=5)


def _env_context(now: datetime) -> TrustedScopeContext:
    principal_id = os.getenv("JARVIS_WORLD_MODEL_QUERY_PRINCIPAL_ID", "").strip()
    sources = frozenset(
        item.strip()
        for item in os.getenv("JARVIS_WORLD_MODEL_QUERY_SOURCES", "").split(",")
        if item.strip()
    )
    if not principal_id or not sources:
        raise PermissionError(
            "World Model query has no host grant configured "
            "(JARVIS_WORLD_MODEL_QUERY_PRINCIPAL_ID / _SOURCES); "
            "failing closed."
        )
    scope_class = os.getenv(
        "JARVIS_WORLD_MODEL_QUERY_SCOPE_CLASS", ScopeClass.GLOBAL.value
    ).strip()
    scope_id = (
        os.getenv("JARVIS_WORLD_MODEL_QUERY_SCOPE_ID", "").strip()
        or os.getenv("JARVIS_WORLD_MODEL_GLOBAL_SCOPE_ID", "").strip()
        or "global"
    )
    return TrustedScopeContext(
        policy_id=os.getenv("JARVIS_WORLD_MODEL_QUERY_POLICY_ID", "").strip()
        or "jarvis.world-model-query",
        policy_version=os.getenv(
            "JARVIS_WORLD_MODEL_QUERY_POLICY_VERSION", ""
        ).strip()
        or "v1",
        principal_id=principal_id,
        authorization_id=os.getenv(
            "JARVIS_WORLD_MODEL_QUERY_AUTHORIZATION_ID", ""
        ).strip()
        or f"host-grant:{principal_id}",
        scope=ScopeReference(scope_class=ScopeClass(scope_class), scope_id=scope_id),
        authorized_source_ids=sources,
        issued_at=now,
        expires_at=now + _CONTEXT_TTL,
    )


class WorldModelQueryAdapter:
    """Read-only World Model memory tool (query_entity / get_snapshot)."""

    adapter_id = "world_model_query_adapter"

    def __init__(
        self,
        *,
        service: WorldModelQueryService | None = None,
        context_provider: Callable[[datetime], TrustedScopeContext] | None = None,
        clock: Callable[[], datetime] | None = None,
    ) -> None:
        self._service = service
        self._context_provider = context_provider or _env_context
        self._clock = clock or (lambda: datetime.now(timezone.utc))

    def _get_service(self) -> WorldModelQueryService:
        if self._service is None:
            self._service = build_world_model_query_service()
        return self._service

    def query_entity(self, entity_id: str, limit: int = 20) -> dict[str, Any]:
        """Active projections of one entity, with provenance+confidence."""
        if isinstance(limit, bool) or not isinstance(limit, int):
            raise ValueError("limit must be an integer")
        if not 1 <= limit <= _MAX_LIMIT:
            raise ValueError(f"limit must be between 1 and {_MAX_LIMIT}")
        now = self._clock()
        page = self._get_service().list_entity_projections(
            self._context_provider(now), entity_id, now=now, limit=limit
        )
        records = sorted(
            page.records,
            key=lambda record: (
                record.active_projection.projection.observed_at,
                record.snapshot_record_id,
            ),
        )
        return {
            "schema_version": 1,
            "scope": page.scope.model_dump(mode="json"),
            "entity_id": page.entity_id,
            "records": [record.model_dump(mode="json") for record in records],
            "has_more": page.has_more,
            "next_cursor": (
                page.next_cursor.model_dump(mode="json")
                if page.next_cursor is not None
                else None
            ),
        }

    def get_snapshot(self, idempotency_key: str) -> dict[str, Any]:
        """One snapshot's active projection, or found=false.

        Missing key, wrong scope and ungranted source are
        indistinguishable to the caller.
        """
        now = self._clock()
        record = self._get_service().get_by_idempotency_key(
            self._context_provider(now), idempotency_key, now=now
        )
        return {
            "schema_version": 1,
            "found": record is not None,
            "record": record.model_dump(mode="json") if record else None,
        }


__all__ = ["WorldModelQueryAdapter"]
