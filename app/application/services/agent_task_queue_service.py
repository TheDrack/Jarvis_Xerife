"""Priority-aware task queue for Jarvis multi-agent coordination.

The queue is backed by the PostgreSQL control-plane migration. It intentionally
uses database-side RPC functions for atomic claims instead of read-then-write
application logic.
"""
from __future__ import annotations

import json
import logging
import os
from datetime import datetime, timedelta, timezone
from threading import Lock
from typing import Any
from uuid import uuid4

from sqlalchemy import text

logger = logging.getLogger(__name__)

# ADR-008 §5.7: a ready task with no eligible worker for over one hour is an
# orphan and must raise an alert. A worker heartbeats on every poll (about
# every 2s when idle), so an agent unseen for 5 minutes is treated as gone.
QUEUE_HEALTH_STALE_AGENT_SECONDS = 300
QUEUE_HEALTH_ORPHANED_READY_SECONDS = 3600


class TaskQueueUnavailable(RuntimeError):
    """Raised when the database does not support the Postgres task queue."""


class AgentTaskQueueService:
    def __init__(self, engine, decision_observer=None):
        self.engine = engine
        self._decision_observer = decision_observer
        self._decision_observer_lock = Lock()

    def _submit_laya_shadow(self, objective: str, task_type: str) -> None:
        """Observe queued task classification without changing queue data."""
        if self._decision_observer is None:
            if os.getenv("JARVIS_LAYA_SHADOW_ENABLED", "").strip().lower() != "true":
                return
            with self._decision_observer_lock:
                if self._decision_observer is None:
                    try:
                        from app.adapters.infrastructure.intelligence.laya_decision_adapter import (
                            LayaDecisionAdapter,
                        )
                        from app.application.services.laya_decision_shadow import (
                            LayaDecisionShadowObserver,
                        )
                        self._decision_observer = LayaDecisionShadowObserver(
                            LayaDecisionAdapter.from_env()
                        )
                    except Exception as exc:
                        logger.debug("[AgentTaskQueue] Laya shadow unavailable: %s", type(exc).__name__)
                        return
        try:
            self._decision_observer.submit({"objective": objective}, task_type)
        except Exception as exc:
            logger.debug("[AgentTaskQueue] Laya shadow submission failed: %s", type(exc).__name__)

    def _ensure_postgres(self) -> None:
        if self.engine.dialect.name != "postgresql":
            raise TaskQueueUnavailable(
                "The shared agent queue requires PostgreSQL and migration "
                "202610230004_priority_routine_scheduler.sql."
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

    def heartbeat(
        self,
        agent_id: str,
        runtime_version: str = "unknown",
        environment: str = "unknown",
        model_provider: str = "unknown",
        available_tools: list[str] | None = None,
        status: str = "available",
        concurrency_limit: int = 1,
        estimated_cost: float = 0,
        coordination_cost: float = 0,
        estimated_latency_seconds: float = 0,
    ) -> dict[str, Any]:
        self._ensure_postgres()
        if status not in {"available", "busy", "offline", "degraded"}:
            raise ValueError("Unsupported agent status")
        if not agent_id.strip():
            raise ValueError("agent_id must not be empty")
        with self.engine.begin() as conn:
            row = conn.execute(text("""
                insert into public.jarvis_agents (
                    agent_id, runtime_version, environment, model_provider, available_tools, status,
                    concurrency_limit, estimated_cost, coordination_cost,
                    estimated_latency_seconds, last_seen_at, updated_at
                ) values (
                    :agent_id, :runtime_version, :environment, :model_provider, cast(:available_tools as jsonb),
                    :status, :concurrency_limit, :estimated_cost, :coordination_cost,
                    :estimated_latency_seconds, now(), now()
                )
                on conflict (agent_id) do update set
                    runtime_version = excluded.runtime_version,
                    environment = excluded.environment,
                    model_provider = excluded.model_provider,
                    available_tools = excluded.available_tools,
                    status = case
                        when public.jarvis_agents.status = 'busy' and excluded.status = 'available'
                        then 'busy' else excluded.status end,
                    concurrency_limit = excluded.concurrency_limit,
                    estimated_cost = excluded.estimated_cost,
                    coordination_cost = excluded.coordination_cost,
                    estimated_latency_seconds = excluded.estimated_latency_seconds,
                    last_seen_at = now(), updated_at = now()
                returning agent_id, status, active_tasks, concurrency_limit, last_seen_at
            """), {
                "agent_id": agent_id,
                "runtime_version": runtime_version,
                "environment": environment,
                "model_provider": (model_provider or "unknown").strip().lower(),
                "available_tools": self._json(available_tools or []),
                "status": status,
                "concurrency_limit": concurrency_limit,
                "estimated_cost": estimated_cost,
                "coordination_cost": coordination_cost,
                "estimated_latency_seconds": estimated_latency_seconds,
            }).mappings().one()
        return dict(row)

    def enqueue(
        self,
        task_id: str,
        objective: str,
        *,
        priority: int = 50,
        task_type: str = "general",
        required_tools: list[str] | None = None,
        constraints: list[Any] | None = None,
        acceptance_criteria: list[Any] | None = None,
        risk_level: str = "low",
        leader_id: str = "jarvis",
        parent_task_id: str | None = None,
        routine_id: str | None = None,
        idempotency_key: str | None = None,
        max_attempts: int = 3,
        expected_value: float = 1,
        max_cost: float | None = None,
        created_by: str | None = None,
        owner_id: str | None = None,
    ) -> dict[str, Any]:
        self._ensure_postgres()
        normalized_creator = self._optional_identity(created_by, "created_by")
        normalized_owner = self._optional_identity(owner_id, "owner_id")
        if not task_id.strip() or not objective.strip():
            raise ValueError("task_id and objective must not be empty")
        if not 0 <= priority <= 1000:
            raise ValueError("priority must be between 0 and 1000")
        if not 1 <= max_attempts <= 20:
            raise ValueError("max_attempts must be between 1 and 20")
        with self.engine.begin() as conn:
            row = conn.execute(text("""
                insert into public.jarvis_agent_tasks (
                    task_id, objective, priority, task_type, required_tools, constraints,
                    acceptance_criteria, risk_level, leader_id, parent_task_id,
                    routine_id, idempotency_key, max_attempts, expected_value, max_cost,
                    created_by, owner_id, status
                ) values (
                    :task_id, :objective, :priority, :task_type, :required_tools,
                    cast(:constraints as jsonb), cast(:acceptance_criteria as jsonb),
                    :risk_level, :leader_id, :parent_task_id, :routine_id,
                    :idempotency_key, :max_attempts, :expected_value, :max_cost,
                    :created_by, :owner_id, 'ready'
                )
                on conflict (idempotency_key) where idempotency_key is not null
                do update set idempotency_key = excluded.idempotency_key
                where public.jarvis_agent_tasks.owner_id is not distinct from excluded.owner_id
                returning task_id, objective, priority, task_type, required_tools,
                          status, created_at, idempotency_key, attempts, max_attempts,
                          created_by, owner_id
            """), {
                "task_id": task_id, "objective": objective, "priority": priority,
                "task_type": task_type, "required_tools": required_tools or [],
                "constraints": self._json(constraints or []),
                "acceptance_criteria": self._json(acceptance_criteria or []),
                "risk_level": risk_level, "leader_id": leader_id,
                "parent_task_id": parent_task_id, "routine_id": routine_id,
                "idempotency_key": idempotency_key, "max_attempts": max_attempts,
                "expected_value": expected_value, "max_cost": max_cost,
                "created_by": normalized_creator, "owner_id": normalized_owner,
            }).mappings().first()
            if row is None:
                raise PermissionError("idempotency_key already belongs to another owner")
        self._submit_laya_shadow(objective, task_type)
        return dict(row)

    def claim_next(self, agent_id: str, lease_seconds: int = 90) -> dict[str, Any] | None:
        self._ensure_postgres()
        with self.engine.begin() as conn:
            recovered = conn.execute(
                text("select public.recover_expired_jarvis_agent_tasks()")
            ).scalar_one()
            if recovered:
                # The RPC already requeued (or failed) the tasks; the count is
                # the only signal that leases expired, so log it instead of
                # discarding it.
                logger.warning(
                    "Recovered %s agent task(s) with expired leases before claim",
                    recovered,
                )
            row = conn.execute(text("""
                select * from public.claim_next_jarvis_agent_task(:agent_id, :lease_seconds)
            """), {"agent_id": agent_id, "lease_seconds": lease_seconds}).mappings().first()
        return dict(row) if row else None

    @staticmethod
    def _tools_as_set(value: Any) -> set[str]:
        """Normalize a jsonb tools column (list or JSON string) to a set."""
        if value is None:
            return set()
        if isinstance(value, str):
            try:
                parsed = json.loads(value)
            except ValueError:
                return set()
            return {str(tool) for tool in parsed} if isinstance(parsed, list) else set()
        if isinstance(value, (list, tuple, set)):
            return {str(tool) for tool in value}
        return set()

    def queue_health(
        self,
        *,
        stale_agent_seconds: int = QUEUE_HEALTH_STALE_AGENT_SECONDS,
        orphaned_ready_seconds: int = QUEUE_HEALTH_ORPHANED_READY_SECONDS,
    ) -> dict[str, Any]:
        """Snapshot queue observability: orphaned ready tasks and stuck leases.

        A ready task is *without an eligible worker* when no recently seen
        agent (``status`` available/busy, ``last_seen_at`` within
        ``stale_agent_seconds``) has spare capacity and announces every tool
        the task requires — the same eligibility rule the claim RPC applies
        (``available_tools @> required_tools``), minus the red/blue-team
        provider rule, which only matters for non-canonical tools. A task
        without an eligible worker for over ``orphaned_ready_seconds``
        (default 1h, ADR-008 §5.7) is *orphaned* and raises a warning log.
        Tasks still claimed with an expired lease are *stuck*; the claim RPC
        recovers them on the next claim, so a non-empty list here means
        recovery has not run since the lease expired.
        """
        self._ensure_postgres()
        if stale_agent_seconds <= 0 or orphaned_ready_seconds <= 0:
            raise ValueError("queue_health thresholds must be positive")
        seen_since = datetime.now(timezone.utc) - timedelta(seconds=stale_agent_seconds)
        with self.engine.connect() as conn:
            status_counts = {
                str(row["status"]): int(row["task_count"])
                for row in conn.execute(
                    text("""
                        select status, count(*) as task_count
                          from public.jarvis_agent_tasks
                         group by status
                    """)
                ).mappings()
            }
            ready_rows = conn.execute(
                text("""
                    select task_id, required_tools,
                           extract(epoch from now() - created_at) as age_seconds
                      from public.jarvis_agent_tasks
                     where status = 'ready'
                       and (parent_task_id is null or exists (
                               select 1 from public.jarvis_agent_tasks parent
                                where parent.task_id = jarvis_agent_tasks.parent_task_id
                                  and parent.status = 'completed'
                           ))
                     order by created_at asc
                """)
            ).mappings().all()
            agent_rows = conn.execute(
                text("""
                    select agent_id, available_tools, status,
                           active_tasks, concurrency_limit
                      from public.jarvis_agents
                     where status in ('available', 'busy')
                       and last_seen_at >= :seen_since
                """),
                {"seen_since": seen_since},
            ).mappings().all()
            stuck_rows = conn.execute(
                text("""
                    select task_id, assigned_agent_id,
                           extract(epoch from now() - lease_expires_at)
                               as lease_overdue_seconds
                      from public.jarvis_agent_tasks
                     where status in ('claimed', 'in_progress', 'verifying')
                       and lease_expires_at is not null
                       and lease_expires_at <= now()
                     order by lease_expires_at asc
                """)
            ).mappings().all()

        live_agents = [
            {
                "agent_id": str(row["agent_id"]),
                "tools": self._tools_as_set(row.get("available_tools")),
                "status": str(row["status"]),
                "active_tasks": int(row.get("active_tasks") or 0),
                "concurrency_limit": int(row.get("concurrency_limit") or 1),
            }
            for row in agent_rows
        ]
        without_eligible: list[dict[str, Any]] = []
        for row in ready_rows:
            required = self._tools_as_set(row.get("required_tools"))
            eligible = any(
                agent["status"] in {"available", "busy"}
                and agent["active_tasks"] < agent["concurrency_limit"]
                and required <= agent["tools"]
                for agent in live_agents
            )
            if not eligible:
                without_eligible.append(
                    {
                        "task_id": str(row["task_id"]),
                        "age_seconds": float(row.get("age_seconds") or 0),
                        "required_tools": sorted(required),
                    }
                )
        orphaned = [
            task
            for task in without_eligible
            if task["age_seconds"] >= orphaned_ready_seconds
        ]
        stuck = [
            {
                "task_id": str(row["task_id"]),
                "assigned_agent_id": (
                    str(row["assigned_agent_id"])
                    if row.get("assigned_agent_id")
                    else None
                ),
                "lease_overdue_seconds": float(
                    row.get("lease_overdue_seconds") or 0
                ),
            }
            for row in stuck_rows
        ]
        if orphaned:
            logger.warning(
                "Agent task queue has %d ready task(s) without an eligible "
                "worker for over %d seconds: %s",
                len(orphaned),
                orphaned_ready_seconds,
                ", ".join(task["task_id"] for task in orphaned),
            )
        elif without_eligible:
            logger.info(
                "Agent task queue has %d ready task(s) without an eligible "
                "worker (not yet orphaned): %s",
                len(without_eligible),
                ", ".join(task["task_id"] for task in without_eligible),
            )
        if stuck:
            logger.warning(
                "Agent task queue has %d task(s) with an expired lease: %s",
                len(stuck),
                ", ".join(task["task_id"] for task in stuck),
            )
        return {
            "status_counts": status_counts,
            "ready_count": int(status_counts.get("ready", 0)),
            "live_agents": len(live_agents),
            "ready_without_eligible_worker": [
                task["task_id"] for task in without_eligible
            ],
            "ready_without_eligible_count": len(without_eligible),
            "orphaned_ready_tasks": orphaned,
            "orphaned_ready_count": len(orphaned),
            "oldest_orphaned_ready_age_seconds": (
                max(task["age_seconds"] for task in orphaned) if orphaned else None
            ),
            "stuck_tasks": stuck,
            "stuck_count": len(stuck),
        }

    def renew_lease(
        self,
        task_id: str,
        agent_id: str,
        attempt_id: str,
        lease_seconds: int = 90,
    ) -> bool:
        """Extend only the current, still-live attempt lease for its assigned agent."""
        self._ensure_postgres()
        if not task_id.strip() or not agent_id.strip() or not attempt_id.strip():
            raise ValueError("task_id, agent_id and attempt_id must not be empty")
        if not isinstance(lease_seconds, int) or not 10 <= lease_seconds <= 3600:
            raise ValueError("lease_seconds must be between 10 and 3600")
        with self.engine.begin() as conn:
            renewed = conn.execute(text("""
                select public.renew_jarvis_agent_task_lease(
                    :task_id, :agent_id, cast(:attempt_id as uuid), :lease_seconds
                )
            """), {
                "task_id": task_id,
                "agent_id": agent_id,
                "attempt_id": attempt_id,
                "lease_seconds": lease_seconds,
            }).scalar_one()
        return bool(renewed)

    def owns_active_attempt(self, task_id: str, agent_id: str, attempt_id: str) -> bool:
        """Verify that this worker still owns the live lease for this exact attempt."""
        self._ensure_postgres()
        if not task_id.strip() or not agent_id.strip() or not attempt_id.strip():
            raise ValueError("task_id, agent_id and attempt_id must not be empty")
        with self.engine.connect() as conn:
            active = conn.execute(text("""
                select exists (
                    select 1
                      from public.jarvis_agent_tasks
                     where task_id = :task_id
                       and assigned_agent_id = :agent_id
                       and attempt_id = cast(:attempt_id as uuid)
                       and status in ('claimed', 'in_progress', 'verifying')
                       and lease_expires_at > now()
                )
            """), {
                "task_id": task_id,
                "agent_id": agent_id,
                "attempt_id": attempt_id,
            }).scalar_one()
        return bool(active)

    def finish(
        self,
        task_id: str,
        agent_id: str,
        attempt_id: str,
        status: str,
        result: dict[str, Any] | None = None,
    ) -> bool:
        self._ensure_postgres()
        with self.engine.begin() as conn:
            value = conn.execute(text("""
                select public.finish_jarvis_agent_task(
                    :task_id, :agent_id, cast(:attempt_id as uuid), :status, cast(:result as jsonb)
                )
            """), {
                "task_id": task_id, "agent_id": agent_id, "attempt_id": attempt_id,
                "status": status, "result": self._json(result or {}),
            }).scalar_one()
        return bool(value)

    def release(
        self,
        task_id: str,
        agent_id: str,
        attempt_id: str,
        reason: str = "worker error",
    ) -> bool:
        """Return a failed attempt to the queue without waiting for its lease."""
        self._ensure_postgres()
        if not task_id.strip() or not agent_id.strip() or not attempt_id.strip():
            raise ValueError("task_id, agent_id and attempt_id must not be empty")
        normalized_reason = (reason or "").strip()[:500] or "worker error"
        with self.engine.begin() as conn:
            value = conn.execute(text("""
                select public.release_jarvis_agent_task(
                    :task_id, :agent_id, cast(:attempt_id as uuid), :reason
                )
            """), {
                "task_id": task_id, "agent_id": agent_id,
                "attempt_id": attempt_id, "reason": normalized_reason,
            }).scalar_one()
        return bool(value)

    def create_routine(
        self,
        routine_key: str,
        name: str,
        *,
        priority: int = 50,
        schedule: dict[str, Any] | None = None,
        task_template: dict[str, Any] | None = None,
        enabled: bool = True,
        created_by: str | None = None,
        owner_id: str | None = None,
    ) -> dict[str, Any]:
        self._ensure_postgres()
        normalized_creator = self._optional_identity(created_by, "created_by")
        normalized_owner = self._optional_identity(owner_id, "owner_id")
        if not routine_key.strip() or not name.strip():
            raise ValueError("routine_key and name must not be empty")
        if not 0 <= priority <= 1000:
            raise ValueError("priority must be between 0 and 1000")
        with self.engine.begin() as conn:
            row = conn.execute(text("""
                insert into public.jarvis_routine_definitions
                    (routine_key, name, priority, schedule, task_template, enabled,
                     created_by, owner_id)
                values (:routine_key, :name, :priority, cast(:schedule as jsonb),
                        cast(:task_template as jsonb), :enabled, :created_by, :owner_id)
                on conflict (routine_key) do update set
                    name = excluded.name, priority = excluded.priority,
                    schedule = excluded.schedule, task_template = excluded.task_template,
                    enabled = excluded.enabled, updated_at = now()
                where public.jarvis_routine_definitions.owner_id
                      is not distinct from excluded.owner_id
                returning routine_id, routine_key, name, priority, schedule,
                          task_template, enabled, last_triggered_at, created_by, owner_id
            """), {
                "routine_key": routine_key, "name": name, "priority": priority,
                "schedule": self._json(schedule or {}),
                "task_template": self._json(task_template or {}),
                "enabled": enabled,
                "created_by": normalized_creator,
                "owner_id": normalized_owner,
            }).mappings().first()
            if row is None:
                raise PermissionError("routine_key already belongs to another owner")
        return dict(row)

    def trigger_routine(
        self,
        routine_key: str,
        run_key: str,
        *,
        owner_id: str | None = None,
    ) -> dict[str, Any]:
        """Materialize one routine run as an idempotent task."""
        self._ensure_postgres()
        normalized_owner = self._optional_identity(owner_id, "owner_id")
        if not routine_key.strip() or not run_key.strip():
            raise ValueError("routine_key and run_key must not be empty")
        with self.engine.begin() as conn:
            routine = conn.execute(text("""
                select routine_id, routine_key, name, priority, task_template, enabled,
                       created_by, owner_id
                  from public.jarvis_routine_definitions
                 where routine_key = :routine_key
                 for update
            """), {"routine_key": routine_key}).mappings().first()
            if not routine:
                raise ValueError("Routine not found")
            if not routine["enabled"]:
                raise ValueError("Routine is disabled")
            routine_owner = self._optional_identity(routine["owner_id"], "owner_id")
            if routine_owner is not None and routine_owner != normalized_owner:
                raise PermissionError("Routine belongs to another owner")
            task_owner = routine_owner or normalized_owner
            task_creator = (
                self._optional_identity(routine["created_by"], "created_by")
                or normalized_owner
            )
            template = routine["task_template"] or {}
            if not isinstance(template, dict) or not template.get("objective"):
                raise ValueError("Routine task_template must contain an objective")
            row = conn.execute(text("""
                insert into public.jarvis_agent_tasks (
                    task_id, objective, priority, task_type, required_tools,
                    constraints, acceptance_criteria, risk_level, leader_id,
                    routine_id, idempotency_key, max_attempts, expected_value,
                    max_cost, created_by, owner_id, status
                ) values (
                    :task_id, :objective, :priority, :task_type, :required_tools,
                    cast(:constraints as jsonb), cast(:acceptance_criteria as jsonb),
                    :risk_level, :leader_id, :routine_id, :idempotency_key,
                    :max_attempts, :expected_value, :max_cost, :created_by, :owner_id, 'ready'
                )
                on conflict (idempotency_key) where idempotency_key is not null
                do update set idempotency_key = excluded.idempotency_key
                where public.jarvis_agent_tasks.owner_id is not distinct from excluded.owner_id
                returning task_id, objective, priority, status, created_at, idempotency_key,
                          created_by, owner_id
            """), {
                "task_id": str(uuid4()),
                "objective": template["objective"],
                "priority": int(template.get("priority", routine["priority"])),
                "task_type": template.get("task_type", "general"),
                "required_tools": template.get("required_tools", []),
                "constraints": self._json(template.get("constraints", [])),
                "acceptance_criteria": self._json(template.get("acceptance_criteria", [])),
                "risk_level": template.get("risk_level", "low"),
                "leader_id": template.get("leader_id", "jarvis"),
                "routine_id": str(routine["routine_id"]),
                "idempotency_key": f"routine:{routine_key}:{run_key}:{task_owner or 'system'}",
                "max_attempts": int(template.get("max_attempts", 3)),
                "expected_value": float(template.get("expected_value", 1)),
                "max_cost": template.get("max_cost"),
                "created_by": task_creator,
                "owner_id": task_owner,
            }).mappings().first()
            if row is None:
                raise PermissionError("routine run idempotency key belongs to another owner")
            conn.execute(text("""
                update public.jarvis_routine_definitions
                   set last_triggered_at = now(), updated_at = now()
                 where routine_id = :routine_id
            """), {"routine_id": str(routine["routine_id"])})
        return dict(row)


    def get_task_owner(self, task_id: str) -> str | None:
        """Return the persisted owner for a task, or None for legacy/internal tasks."""
        self._ensure_postgres()
        if not task_id.strip():
            raise ValueError("task_id must not be empty")
        with self.engine.connect() as conn:
            row = conn.execute(
                text("""
                    select owner_id
                      from public.jarvis_agent_tasks
                     where task_id = :task_id
                """),
                {"task_id": task_id},
            ).mappings().first()
        return self._optional_identity(row["owner_id"], "owner_id") if row else None
