from types import SimpleNamespace
from unittest.mock import MagicMock

import pytest

from app.application.services.agent_task_queue_service import (
    AgentTaskQueueService, TaskQueueUnavailable,
)


def test_queue_rejects_sqlite_without_touching_database():
    engine = SimpleNamespace(dialect=SimpleNamespace(name="sqlite"))
    service = AgentTaskQueueService(engine)
    with pytest.raises(TaskQueueUnavailable):
        service.claim_next("chatgpt")


def test_priority_validation_is_explicit_before_database_call():
    engine = SimpleNamespace(dialect=SimpleNamespace(name="postgresql"))
    service = AgentTaskQueueService(engine)
    service.engine.begin = MagicMock(side_effect=AssertionError("DB must not be called"))
    with pytest.raises(ValueError, match="priority"):
        service.enqueue("task-1", "test", priority=1001)


def test_max_attempts_validation_is_explicit_before_database_call():
    engine = SimpleNamespace(dialect=SimpleNamespace(name="postgresql"))
    service = AgentTaskQueueService(engine)
    service.engine.begin = MagicMock(side_effect=AssertionError("DB must not be called"))
    with pytest.raises(ValueError, match="max_attempts"):
        service.enqueue("task-1", "test", max_attempts=0)


def test_empty_agent_id_is_rejected_before_database_call():
    engine = SimpleNamespace(dialect=SimpleNamespace(name="postgresql"))
    service = AgentTaskQueueService(engine)
    service.engine.begin = MagicMock(side_effect=AssertionError("DB must not be called"))
    with pytest.raises(ValueError, match="agent_id"):
        service.heartbeat("")



def test_release_rejects_empty_identifiers_before_database_call():
    engine = SimpleNamespace(dialect=SimpleNamespace(name="postgresql"))
    service = AgentTaskQueueService(engine)
    service.engine.begin = MagicMock(side_effect=AssertionError("DB must not be called"))
    with pytest.raises(ValueError, match="attempt_id"):
        service.release("task-1", "mini-1", "  ")


def test_release_calls_the_queue_rpc_with_attempt_scope():
    engine = SimpleNamespace(dialect=SimpleNamespace(name="postgresql"))
    service = AgentTaskQueueService(engine)
    connection = MagicMock()
    connection.execute.return_value.scalar_one.return_value = True
    transaction = MagicMock()
    transaction.__enter__.return_value = connection
    engine.begin = MagicMock(return_value=transaction)

    released = service.release(
        "task-1", "mini-1", "00000000-0000-0000-0000-000000000001", "provider dropped"
    )

    statement = str(connection.execute.call_args.args[0])
    params = connection.execute.call_args.args[1]
    assert released is True
    assert "release_jarvis_agent_task" in statement
    assert params == {
        "task_id": "task-1",
        "agent_id": "mini-1",
        "attempt_id": "00000000-0000-0000-0000-000000000001",
        "reason": "provider dropped",
    }


def test_release_reports_a_refused_attempt_as_false():
    engine = SimpleNamespace(dialect=SimpleNamespace(name="postgresql"))
    service = AgentTaskQueueService(engine)
    connection = MagicMock()
    connection.execute.return_value.scalar_one.return_value = False
    transaction = MagicMock()
    transaction.__enter__.return_value = connection
    engine.begin = MagicMock(return_value=transaction)

    assert service.release("task-1", "mini-1", "00000000-0000-0000-0000-000000000001") is False


def test_heartbeat_persists_model_provider_and_refreshes_presence():
    engine = SimpleNamespace(dialect=SimpleNamespace(name="postgresql"))
    service = AgentTaskQueueService(engine)
    connection = MagicMock()
    connection.execute.return_value.mappings.return_value.one.return_value = {
        "agent_id": "runtime-test",
        "status": "available",
        "active_tasks": 0,
        "concurrency_limit": 1,
        "last_seen_at": "now",
    }
    transaction = MagicMock()
    transaction.__enter__.return_value = connection
    engine.begin = MagicMock(return_value=transaction)

    result = service.heartbeat(
        agent_id="runtime-test",
        model_provider="Venice",
        available_tools=["llm.chat", "jarvis.queue"],
    )

    statement = str(connection.execute.call_args.args[0])
    params = connection.execute.call_args.args[1]
    assert "model_provider" in statement
    assert params["model_provider"] == "venice"
    assert params["agent_id"] == "runtime-test"
    assert params["available_tools"] == '["llm.chat", "jarvis.queue"]'
    assert result["agent_id"] == "runtime-test"


def _ownership_service_with_connection():
    engine = SimpleNamespace(dialect=SimpleNamespace(name="postgresql"))
    service = AgentTaskQueueService(engine)
    connection = MagicMock()
    connection.__enter__.return_value = connection
    transaction = MagicMock()
    transaction.__enter__.return_value = connection
    engine.begin = MagicMock(return_value=transaction)
    engine.connect = MagicMock(return_value=connection)
    return service, connection


def test_enqueue_persists_creator_and_owner_and_scopes_idempotency():
    service, connection = _ownership_service_with_connection()
    connection.execute.return_value.mappings.return_value.first.return_value = {
        "task_id": "task-owned", "owner_id": "owner-1", "created_by": "owner-1"
    }

    result = service.enqueue(
        "task-owned", "owned objective", idempotency_key="owner-scoped-key",
        created_by="owner-1", owner_id="owner-1",
    )

    statement = str(connection.execute.call_args.args[0])
    params = connection.execute.call_args.args[1]
    assert result["owner_id"] == "owner-1"
    assert "created_by" in statement and "owner_id" in statement
    assert "is not distinct from excluded.owner_id" in statement.lower()
    assert params["created_by"] == params["owner_id"] == "owner-1"


def test_enqueue_rejects_idempotency_key_owned_by_another_user():
    service, connection = _ownership_service_with_connection()
    connection.execute.return_value.mappings.return_value.first.return_value = None

    with pytest.raises(PermissionError, match="another owner"):
        service.enqueue(
            "task-2", "cross-owner idempotency",
            idempotency_key="shared-key", created_by="owner-2", owner_id="owner-2",
        )


def test_create_routine_persists_owner_and_rejects_cross_owner_upsert():
    service, connection = _ownership_service_with_connection()
    connection.execute.return_value.mappings.return_value.first.return_value = {
        "routine_key": "daily", "owner_id": "owner-1", "created_by": "owner-1"
    }

    result = service.create_routine(
        "daily", "Daily", created_by="owner-1", owner_id="owner-1"
    )

    statement = str(connection.execute.call_args.args[0])
    params = connection.execute.call_args.args[1]
    assert result["owner_id"] == "owner-1"
    assert "is not distinct from excluded.owner_id" in statement.lower()
    assert params["created_by"] == params["owner_id"] == "owner-1"


def test_create_routine_rejects_cross_owner_upsert():
    service, connection = _ownership_service_with_connection()
    connection.execute.return_value.mappings.return_value.first.return_value = None

    with pytest.raises(PermissionError, match="another owner"):
        service.create_routine(
            "daily", "Hijack", created_by="owner-2", owner_id="owner-2"
        )


def test_trigger_routine_rejects_foreign_owner():
    service, connection = _ownership_service_with_connection()
    connection.execute.return_value.mappings.return_value.first.return_value = {
        "routine_id": "routine-1", "routine_key": "private", "name": "Private",
        "priority": 50, "task_template": {"objective": "run"}, "enabled": True,
        "created_by": "owner-1", "owner_id": "owner-1",
    }

    with pytest.raises(PermissionError, match="another owner"):
        service.trigger_routine("private", "run-1", owner_id="owner-2")

    assert connection.execute.call_count == 1


def test_triggering_shared_routine_scopes_idempotency_per_owner():
    service, connection = _ownership_service_with_connection()
    routine = {
        "routine_id": "routine-1", "routine_key": "shared", "name": "Shared",
        "priority": 50, "task_template": {"objective": "run"}, "enabled": True,
        "created_by": None, "owner_id": None,
    }
    select_result = MagicMock()
    select_result.mappings.return_value.first.return_value = routine
    insert_result = MagicMock()
    insert_result.mappings.return_value.first.return_value = {
        "task_id": "task-1", "owner_id": "owner-2", "created_by": "owner-2"
    }
    connection.execute.side_effect = [select_result, insert_result, MagicMock()]

    result = service.trigger_routine("shared", "run-1", owner_id="owner-2")

    insert_params = connection.execute.call_args_list[1].args[1]
    assert result["owner_id"] == "owner-2"
    assert insert_params["created_by"] == insert_params["owner_id"] == "owner-2"
    assert insert_params["idempotency_key"] == "routine:shared:run-1:owner-2"


def test_get_task_owner_returns_persisted_owner():
    service, connection = _ownership_service_with_connection()
    connection.execute.return_value.mappings.return_value.first.return_value = {
        "owner_id": "owner-42"
    }

    assert service.get_task_owner("task-42") == "owner-42"


def test_owns_active_attempt_checks_agent_fence_and_live_lease():
    service, connection = _ownership_service_with_connection()
    connection.execute.return_value.scalar_one.return_value = True

    owned = service.owns_active_attempt(
        "task-1", "worker-1", "00000000-0000-0000-0000-000000000001"
    )

    statement = str(connection.execute.call_args.args[0]).lower()
    params = connection.execute.call_args.args[1]
    assert owned is True
    assert "assigned_agent_id" in statement
    assert "attempt_id" in statement
    assert "lease_expires_at > now()" in statement
    assert params == {
        "task_id": "task-1", "agent_id": "worker-1",
        "attempt_id": "00000000-0000-0000-0000-000000000001",
    }


def test_owns_active_attempt_returns_false_for_stale_attempt():
    service, connection = _ownership_service_with_connection()
    connection.execute.return_value.scalar_one.return_value = False

    assert service.owns_active_attempt(
        "task-1", "worker-1", "00000000-0000-0000-0000-000000000001"
    ) is False


def test_owns_active_attempt_rejects_empty_identity_before_database_call():
    engine = SimpleNamespace(dialect=SimpleNamespace(name="postgresql"))
    service = AgentTaskQueueService(engine)
    service.engine.connect = MagicMock(side_effect=AssertionError("DB must not be called"))

    with pytest.raises(ValueError, match="task_id"):
        service.owns_active_attempt("", "worker-1", "00000000-0000-0000-0000-000000000001")


def test_renew_lease_uses_attempt_fence_and_requested_duration():
    engine = SimpleNamespace(dialect=SimpleNamespace(name="postgresql"))
    service = AgentTaskQueueService(engine)
    connection = MagicMock()
    connection.execute.return_value.scalar_one.return_value = True
    transaction = MagicMock()
    transaction.__enter__.return_value = connection
    engine.begin = MagicMock(return_value=transaction)

    renewed = service.renew_lease(
        "task-1", "worker-1", "00000000-0000-0000-0000-000000000001", 120
    )

    statement = str(connection.execute.call_args.args[0])
    params = connection.execute.call_args.args[1]
    assert renewed is True
    assert "renew_jarvis_agent_task_lease" in statement
    assert params == {
        "task_id": "task-1", "agent_id": "worker-1",
        "attempt_id": "00000000-0000-0000-0000-000000000001",
        "lease_seconds": 120,
    }


def test_renew_lease_rejects_expired_or_stale_attempt():
    engine = SimpleNamespace(dialect=SimpleNamespace(name="postgresql"))
    service = AgentTaskQueueService(engine)
    connection = MagicMock()
    connection.execute.return_value.scalar_one.return_value = False
    transaction = MagicMock()
    transaction.__enter__.return_value = connection
    engine.begin = MagicMock(return_value=transaction)

    assert service.renew_lease(
        "task-1", "worker-1", "00000000-0000-0000-0000-000000000001"
    ) is False


def test_renew_lease_validates_duration_and_identifiers_before_database_call():
    engine = SimpleNamespace(dialect=SimpleNamespace(name="postgresql"))
    service = AgentTaskQueueService(engine)
    service.engine.begin = MagicMock(side_effect=AssertionError("DB must not be called"))

    with pytest.raises(ValueError, match="lease_seconds"):
        service.renew_lease("task-1", "worker-1", "attempt", 0)
    with pytest.raises(ValueError, match="task_id"):
        service.renew_lease(" ", "worker-1", "attempt", 90)


# --- Queue observability (ADR-008 §5.7) -------------------------------------

class _FakeMappings:
    """Minimal stand-in for a SQLAlchemy MappingResult (iterable + .all())."""

    def __init__(self, rows):
        self._rows = rows

    def __iter__(self):
        return iter(self._rows)

    def all(self):
        return list(self._rows)


class _FakeResult:
    def __init__(self, rows):
        self._rows = rows

    def mappings(self):
        return _FakeMappings(self._rows)


def _queue_health_service(rows):
    """Service whose connection answers queue_health queries from `rows`.

    `rows` maps a substring of the SQL statement to the list of row dicts
    returned by ``mappings().all()`` for that query.
    """
    engine = SimpleNamespace(dialect=SimpleNamespace(name="postgresql"))
    service = AgentTaskQueueService(engine)
    connection = MagicMock()

    def _execute(statement, params=None):
        text_statement = str(statement)
        for marker, result_rows in rows.items():
            if marker in text_statement:
                return _FakeResult(result_rows)
        raise AssertionError(f"unexpected queue_health query: {text_statement}")

    connection.execute.side_effect = _execute
    context = MagicMock()
    context.__enter__.return_value = connection
    engine.connect = MagicMock(return_value=context)
    return service


def test_queue_health_flags_orphaned_ready_task_without_eligible_worker(caplog):
    service = _queue_health_service({
        "group by status": [
            {"status": "ready", "task_count": 1},
        ],
        "status = 'ready'": [
            {
                "task_id": "orphan-1",
                "required_tools": ["repository_read"],
                "age_seconds": 7200,
            },
        ],
        "from public.jarvis_agents": [
            {
                "agent_id": "mini-1",
                "available_tools": ["text_reasoning"],
                "status": "available",
                "active_tasks": 0,
                "concurrency_limit": 1,
            },
        ],
        "lease_expires_at <= now()": [],
    })
    with caplog.at_level("WARNING"):
        snapshot = service.queue_health()

    assert snapshot["ready_count"] == 1
    assert snapshot["live_agents"] == 1
    assert snapshot["ready_without_eligible_worker"] == ["orphan-1"]
    assert snapshot["ready_without_eligible_count"] == 1
    assert snapshot["orphaned_ready_count"] == 1
    assert snapshot["orphaned_ready_tasks"][0]["task_id"] == "orphan-1"
    assert snapshot["oldest_orphaned_ready_age_seconds"] == 7200
    assert snapshot["stuck_count"] == 0
    assert "orphan-1" in caplog.text


def test_queue_health_does_not_flag_eligible_ready_task():
    service = _queue_health_service({
        "group by status": [
            {"status": "ready", "task_count": 1},
        ],
        "status = 'ready'": [
            {
                "task_id": "task-1",
                "required_tools": ["text_reasoning"],
                "age_seconds": 7200,
            },
        ],
        "from public.jarvis_agents": [
            {
                "agent_id": "mini-1",
                "available_tools": '["text_reasoning"]',
                "status": "available",
                "active_tasks": 0,
                "concurrency_limit": 1,
            },
        ],
        "lease_expires_at <= now()": [],
    })
    snapshot = service.queue_health()

    assert snapshot["ready_without_eligible_count"] == 0
    assert snapshot["orphaned_ready_count"] == 0
    assert snapshot["oldest_orphaned_ready_age_seconds"] is None


def test_queue_health_flags_stuck_task_with_expired_lease(caplog):
    service = _queue_health_service({
        "group by status": [
            {"status": "claimed", "task_count": 1},
        ],
        "status = 'ready'": [],
        "from public.jarvis_agents": [],
        "lease_expires_at <= now()": [
            {
                "task_id": "stuck-1",
                "assigned_agent_id": "mini-1",
                "lease_overdue_seconds": 600,
            },
        ],
    })
    with caplog.at_level("WARNING"):
        snapshot = service.queue_health()

    assert snapshot["stuck_count"] == 1
    assert snapshot["stuck_tasks"][0]["task_id"] == "stuck-1"
    assert snapshot["stuck_tasks"][0]["lease_overdue_seconds"] == 600
    assert "stuck-1" in caplog.text


def test_queue_health_rejects_non_postgres_engine():
    engine = SimpleNamespace(dialect=SimpleNamespace(name="sqlite"))
    service = AgentTaskQueueService(engine)
    with pytest.raises(TaskQueueUnavailable):
        service.queue_health()


def test_claim_next_logs_recovered_expired_leases(caplog):
    engine = SimpleNamespace(dialect=SimpleNamespace(name="postgresql"))
    service = AgentTaskQueueService(engine)
    connection = MagicMock()
    recover_result = MagicMock()
    recover_result.scalar_one.return_value = 2
    claim_result = MagicMock()
    claim_result.mappings.return_value.first.return_value = None
    connection.execute.side_effect = [recover_result, claim_result]
    transaction = MagicMock()
    transaction.__enter__.return_value = connection
    engine.begin = MagicMock(return_value=transaction)

    with caplog.at_level("WARNING"):
        assert service.claim_next("mini-1") is None

    assert "Recovered 2 agent task(s) with expired leases" in caplog.text
