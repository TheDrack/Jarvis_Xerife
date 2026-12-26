"""World Model memory as an agent tool, end to end via the dispatcher.

The tool arguments carry no principal/scope/grant: identity is issued
by the host composition (context provider), the dispatcher authorizer
enforces the capability grant, and an agent without either fails
closed before any repository read.
"""

from __future__ import annotations

from datetime import datetime, timedelta, timezone

import pytest

from app.adapters.infrastructure.intelligence.world_model_query_adapter import (
    WorldModelQueryAdapter,
)
from app.application.services.world_model_query import WorldModelQueryService
from app.runtime.toolbox import ToolDispatcher, ToolRegistry
from app.runtime.toolbox.host_authorization import (
    HostToolAuthorizationPolicy,
    TrustedToolPrincipal,
)
from tests.application.test_world_model_query import (
    NOW,
    FakeHistory,
    FakeRepository,
    confidence_profile,
    global_context,
    global_fixture,
    observation,
    policy,
    make_view,
)

CAPABILITY = "intelligence.world_model.read"


def build_adapter(repository, history, context=None):
    return WorldModelQueryAdapter(
        service=WorldModelQueryService(repository=repository, history=history),
        context_provider=lambda now: context or global_context(),
        clock=lambda: NOW,
    )


def dispatcher(adapter, *, capabilities=(CAPABILITY,)):
    principal = TrustedToolPrincipal(
        principal_id="agent:test",
        session_id="session:test",
        capabilities=frozenset(capabilities),
    )
    return ToolDispatcher(
        ToolRegistry.from_file(),
        resolver=lambda adapter_id: (
            adapter if adapter_id == "world_model_query_adapter" else None
        ),
        authorizer=HostToolAuthorizationPolicy(
            principal_resolver=lambda: principal,
            clock=lambda: datetime.now(timezone.utc),
        ),
    )


def test_tool_is_registered_read_only_with_stable_capability():
    registry = ToolRegistry.from_file()
    for tool_id in (
        "intelligence.world_model.query_entity",
        "intelligence.world_model.get_snapshot",
    ):
        manifest = registry.get(tool_id, "1.0.0")
        assert manifest is not None
        assert manifest.execution_mode == "read_only"
        assert manifest.capabilities == (CAPABILITY,)
        assert manifest.adapter_id == "world_model_query_adapter"


def test_authorized_agent_queries_memory_with_provenance_and_confidence():
    obs, view = global_fixture(confidence=confidence_profile())
    repo, history = FakeRepository([view]), FakeHistory([obs])
    entity_id = view.active_projection.projection.entity_id

    result = dispatcher(build_adapter(repo, history)).dispatch(
        {
            "tool_id": "intelligence.world_model.query_entity",
            "tool_version": "1.0.0",
            "arguments": {"entity_id": entity_id, "limit": 10},
            "scope": "world_model:read",
        }
    )

    assert result.success is True, result
    assert result.output["schema_version"] == 1
    assert result.output["entity_id"] == entity_id
    (record,) = result.output["records"]
    provenance = record["provenance"]
    assert provenance["source_reference"]["source_id"] == "usgs_earthquakes"
    assert provenance["evidence"][0]["url"] == "https://example.org/quake/1"
    confidence = provenance["confidence"]
    assert confidence["source_reliability"]["value"] == 0.9
    assert confidence["identity_match_confidence"] is None
    assert confidence["assertion_confidence"] is None


def test_get_snapshot_found_and_missing_are_structured():
    obs, view = global_fixture()
    repo, history = FakeRepository([view]), FakeHistory([obs])
    disp = dispatcher(build_adapter(repo, history))

    found = disp.dispatch(
        {
            "tool_id": "intelligence.world_model.get_snapshot",
            "tool_version": "1.0.0",
            "arguments": {"idempotency_key": view.snapshot.idempotency_key},
            "scope": "local",
        }
    )
    assert found.success is True
    assert found.output["found"] is True
    assert found.output["record"]["provenance"]["confidence"] is None

    missing = disp.dispatch(
        {
            "tool_id": "intelligence.world_model.get_snapshot",
            "tool_version": "1.0.0",
            "arguments": {"idempotency_key": "0" * 64},
            "scope": "local",
        }
    )
    assert missing.success is True
    assert missing.output == {"schema_version": 1, "found": False, "record": None}


def test_agent_without_capability_grant_fails_closed_before_any_read():
    obs, view = global_fixture()
    repo, history = FakeRepository([view]), FakeHistory([obs])
    entity_id = view.active_projection.projection.entity_id

    result = dispatcher(
        build_adapter(repo, history), capabilities=("text_reasoning",)
    ).dispatch(
        {
            "tool_id": "intelligence.world_model.query_entity",
            "tool_version": "1.0.0",
            "arguments": {"entity_id": entity_id},
            "scope": "world_model:read",
        }
    )

    assert result.success is False
    assert result.error_code == "authorization_denied"
    assert repo.calls == 0
    assert history.calls == 0


def test_wrong_scope_context_leaks_nothing():
    # Host issued a context for another scope/source: the global record
    # must be invisible, exactly like a missing one.
    from tests.application.test_world_model_query import USER_A_SCOPE, user_context

    obs, view = global_fixture()
    repo, history = FakeRepository([view]), FakeHistory([obs])
    adapter = build_adapter(repo, history, context=user_context(USER_A_SCOPE))

    result = dispatcher(adapter).dispatch(
        {
            "tool_id": "intelligence.world_model.get_snapshot",
            "tool_version": "1.0.0",
            "arguments": {"idempotency_key": view.snapshot.idempotency_key},
            "scope": "world_model:read",
        }
    )

    assert result.success is True
    assert result.output["found"] is False
    assert result.output["record"] is None


def test_limit_and_deterministic_ordering():
    obs1, view1 = global_fixture()
    obs2 = observation(entity_id="quake-1", observed_at=NOW + timedelta(hours=1))
    decision = policy().classify("usgs_earthquakes", now=NOW)
    view2 = make_view(obs2, decision, "snap-global-2")
    repo = FakeRepository([view2, view1])  # reversed on purpose
    history = FakeHistory([obs1, obs2])
    entity_id = view1.active_projection.projection.entity_id

    result = dispatcher(build_adapter(repo, history)).dispatch(
        {
            "tool_id": "intelligence.world_model.query_entity",
            "tool_version": "1.0.0",
            "arguments": {"entity_id": entity_id, "limit": 1},
            "scope": "world_model:read",
        }
    )

    assert result.success is True
    assert [r["snapshot_record_id"] for r in result.output["records"]] == [
        "snap-global-1"
    ]
    assert result.output["has_more"] is True
    assert result.output["next_cursor"] is not None


def test_no_host_grant_configured_fails_closed(monkeypatch):
    monkeypatch.delenv("JARVIS_WORLD_MODEL_QUERY_PRINCIPAL_ID", raising=False)
    monkeypatch.delenv("JARVIS_WORLD_MODEL_QUERY_SOURCES", raising=False)
    adapter = WorldModelQueryAdapter(
        service=WorldModelQueryService(
            repository=FakeRepository(), history=FakeHistory()
        ),
        clock=lambda: NOW,
    )
    with pytest.raises(PermissionError):
        adapter.query_entity("entity:" + "a" * 64)


def test_env_host_grant_issues_scoped_context(monkeypatch):
    monkeypatch.setenv("JARVIS_WORLD_MODEL_QUERY_PRINCIPAL_ID", "agent:internal")
    monkeypatch.setenv(
        "JARVIS_WORLD_MODEL_QUERY_SOURCES", "usgs_earthquakes,nasa_eonet"
    )
    obs, view = global_fixture()
    repo, history = FakeRepository([view]), FakeHistory([obs])
    adapter = WorldModelQueryAdapter(
        service=WorldModelQueryService(repository=repo, history=history),
        clock=lambda: datetime.now(timezone.utc),
    )
    # Context policy defaults differ from the fixture policy, but the
    # service was built without an expected-policy binding, so the
    # host-issued context is accepted on its own validity window.
    output = adapter.get_snapshot(view.snapshot.idempotency_key)
    assert output["found"] is True
