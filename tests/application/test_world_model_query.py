"""Scoped World Model query service tests (C1, ADR-007, no network).

Covers the acceptance surface of the read consumer: scope isolation on
the query itself, provenance joined from the evidence row, confidence
exposed when declared and null when absent, and unauthorized principals
failing closed before any read.
"""

from __future__ import annotations

from datetime import datetime, timedelta, timezone
from unittest import mock

import pytest

from app.application.services.world_model_query import (
    WorldModelQueryIntegrityError,
    WorldModelQueryNotAuthorized,
    WorldModelQueryService,
    build_world_model_query_service,
)
from app.domain.intelligence.contracts import (
    ConfidenceDimension,
    IntelligenceEvidence,
    IntelligenceObservation,
    ObservationConfidenceProfile,
    SourceObservationReference,
)
from app.domain.intelligence.source_scope_policy import (
    ScopeClass,
    ScopeReference,
    SourceScopeDefinition,
    SourceScopePolicy,
    TrustedScopeContext,
    VisibilityClass,
)
from app.domain.intelligence.world_model import WorldModelProjector
from app.domain.intelligence.world_model_repository import (
    WorldModelProjectionRecord,
    WorldModelSnapshotCursor,
    WorldModelSnapshotPage,
    WorldModelSnapshotRecord,
    WorldModelSnapshotView,
    WorldModelWrite,
    canonical_observation_hash,
)

NOW = datetime(2026, 12, 26, 12, 0, tzinfo=timezone.utc)
POLICY_ID = "jarvis.world-model-query-test"
POLICY_VERSION = "v1"


def observation(
    source_id="usgs_earthquakes",
    entity_id="quake-1",
    *,
    confidence=None,
    observed_at=NOW,
):
    return IntelligenceObservation(
        observation_id=f"{source_id}:{entity_id}",
        source_id=source_id,
        entity_type="earthquake",
        entity_id=entity_id,
        observed_at=observed_at,
        attributes={"magnitude": 5.1},
        evidence=(
            IntelligenceEvidence(
                source_id=source_id,
                source_name=source_id,
                url="https://example.org/quake/1",
                collected_at=NOW,
                license_or_terms="public",
            ),
        ),
        confidence=confidence,
    )


def confidence_profile():
    return ObservationConfidenceProfile(
        source_reliability=ConfidenceDimension(
            value=0.9, method="source-policy", version="1"
        ),
        observation_confidence=ConfidenceDimension(
            value=0.75, method="producer-declared", version="1"
        ),
        # identity_match_confidence and assertion_confidence stay null.
    )


def policy():
    return SourceScopePolicy(
        policy_id=POLICY_ID,
        policy_version=POLICY_VERSION,
        sources=(
            SourceScopeDefinition(
                source_id="usgs_earthquakes",
                scope_class=ScopeClass.GLOBAL,
                visibility=VisibilityClass.PUBLIC,
                projection_allowed=True,
                retention_policy_id="world-model-global-90d",
                sensitivity_class="public",
            ),
            SourceScopeDefinition(
                source_id="private_feed",
                scope_class=ScopeClass.USER,
                visibility=VisibilityClass.PRIVATE,
                projection_allowed=True,
                retention_policy_id="world-model-private-90d",
                sensitivity_class="private",
            ),
        ),
        global_scope_id="global",
        valid_from=NOW - timedelta(days=1),
    )


def context(
    scope,
    *,
    sources,
    principal_id="internal-reader",
    issued_at=None,
    expires_at=None,
):
    return TrustedScopeContext(
        policy_id=POLICY_ID,
        policy_version=POLICY_VERSION,
        principal_id=principal_id,
        authorization_id=f"auth:{principal_id}",
        scope=scope,
        authorized_source_ids=frozenset(sources),
        issued_at=issued_at or NOW - timedelta(hours=1),
        expires_at=expires_at or NOW + timedelta(hours=1),
    )


GLOBAL_SCOPE = ScopeReference(scope_class=ScopeClass.GLOBAL, scope_id="global")
USER_A_SCOPE = ScopeReference(scope_class=ScopeClass.USER, scope_id="user-a")
USER_B_SCOPE = ScopeReference(scope_class=ScopeClass.USER, scope_id="user-b")


def global_context(**kwargs):
    kwargs.setdefault("sources", {"usgs_earthquakes"})
    return context(GLOBAL_SCOPE, **kwargs)


def user_context(scope=USER_A_SCOPE, **kwargs):
    kwargs.setdefault("sources", {"private_feed"})
    kwargs.setdefault("principal_id", f"reader:{scope.scope_id}")
    return context(scope, **kwargs)


def make_view(obs, decision, record_id):
    projector = WorldModelProjector(
        projector_id="world-model", projector_version="v1"
    )
    projection = projector.project(
        obs,
        scope_id=decision.scope.scope_id,
        snapshot_content_hash=canonical_observation_hash(obs),
    )
    write = WorldModelWrite(
        source_snapshot=obs, projection=projection, scope_decision=decision
    )
    return WorldModelSnapshotView(
        snapshot=WorldModelSnapshotRecord.from_write(
            write, record_id=record_id, recorded_at=NOW
        ),
        active_projection=WorldModelProjectionRecord(
            record_id=f"proj:{record_id}",
            snapshot_record_id=record_id,
            scope_decision=decision,
            projection=projection,
            recorded_at=NOW,
            record_version=1,
        ),
    )


class FakeRepository:
    """Scope-exact in-memory read port, mirroring the adapter contract."""

    def __init__(self, views=()):
        self.views = list(views)
        self.calls = 0
        self.leak_scope = False
        self.wrong_page_scope = False

    def get_snapshot_by_idempotency_key(self, scope, idempotency_key):
        self.calls += 1
        for view in self.views:
            if view.snapshot.idempotency_key != idempotency_key:
                continue
            if self.leak_scope or view.snapshot.scope == scope:
                return view
        return None

    def list_snapshots(self, scope, entity_id, *, cursor=None, limit=100):
        self.calls += 1
        records = [
            view
            for view in self.views
            if view.snapshot.scope == scope
            and view.active_projection.projection.entity_id == entity_id
        ]
        records.sort(
            key=lambda view: (
                view.active_projection.projection.observed_at,
                view.snapshot.record_id,
            )
        )
        if cursor is not None:
            records = [
                view
                for view in records
                if (
                    view.active_projection.projection.observed_at,
                    view.snapshot.record_id,
                )
                > (cursor.observed_at, cursor.record_id)
            ]
        page_records = tuple(records[:limit])
        has_more = len(records) > limit
        next_cursor = None
        if has_more:
            last = page_records[-1]
            next_cursor = WorldModelSnapshotCursor(
                observed_at=last.active_projection.projection.observed_at,
                record_id=last.snapshot.record_id,
            )
        return WorldModelSnapshotPage(
            scope=USER_B_SCOPE if self.wrong_page_scope else scope,
            entity_id=entity_id,
            records=() if self.wrong_page_scope else page_records,
            next_cursor=None if self.wrong_page_scope else next_cursor,
            has_more=False if self.wrong_page_scope else has_more,
        )


class FakeHistory:
    def __init__(self, observations=()):
        self.by_reference = {
            SourceObservationReference.from_observation(obs): obs
            for obs in observations
        }
        self.calls = 0
        self.tampered = None

    def get_observation(self, reference):
        self.calls += 1
        if self.tampered is not None:
            return self.tampered
        return self.by_reference.get(reference)


def global_fixture(*, confidence=None):
    obs = observation(confidence=confidence)
    decision = policy().classify("usgs_earthquakes", now=NOW)
    view = make_view(obs, decision, "snap-global-1")
    return obs, view


def private_fixture(scope, record_id):
    obs = observation(source_id="private_feed", entity_id="quake-1")
    decision = policy().classify(
        "private_feed", now=NOW, context=user_context(scope)
    )
    assert decision.scope == scope
    return obs, make_view(obs, decision, record_id)


def service(repository, history):
    return WorldModelQueryService(repository=repository, history=history)


# -- authorized reads: projection + provenance + confidence -------------


def test_authorized_query_returns_projection_provenance_and_confidence():
    obs, view = global_fixture(confidence=confidence_profile())
    repo, history = FakeRepository([view]), FakeHistory([obs])

    result = service(repo, history).get_by_idempotency_key(
        global_context(), view.snapshot.idempotency_key, now=NOW
    )

    assert result is not None
    assert result.scope == GLOBAL_SCOPE
    assert result.snapshot_record_id == "snap-global-1"
    projection = result.active_projection.projection
    assert projection.entity_id == view.active_projection.projection.entity_id
    provenance = result.provenance
    assert provenance.source_reference == view.snapshot.source_reference
    assert provenance.scope_decision.policy_id == POLICY_ID
    assert provenance.scope_decision.scope == GLOBAL_SCOPE
    assert provenance.content_hash == view.snapshot.content_hash
    assert provenance.content_hash == projection.snapshot_content_hash
    assert [str(item.url) for item in provenance.evidence] == [
        "https://example.org/quake/1"
    ]
    confidence = provenance.confidence
    assert confidence is not None
    assert confidence.source_reliability.value == 0.9
    assert confidence.source_reliability.method == "source-policy"
    assert confidence.observation_confidence.value == 0.75
    # Unknown dimensions stay null, never invented.
    assert confidence.identity_match_confidence is None
    assert confidence.assertion_confidence is None


def test_absent_confidence_profile_stays_null():
    obs, view = global_fixture(confidence=None)
    repo, history = FakeRepository([view]), FakeHistory([obs])

    result = service(repo, history).get_by_idempotency_key(
        global_context(), view.snapshot.idempotency_key, now=NOW
    )

    assert result is not None
    assert result.provenance.confidence is None
    assert result.model_dump(mode="json")["provenance"]["confidence"] is None


def test_list_entity_projections_paginates_within_scope():
    obs1, view1 = global_fixture()
    obs2 = observation(
        entity_id="quake-1", observed_at=NOW + timedelta(hours=1)
    )
    decision = policy().classify("usgs_earthquakes", now=NOW)
    view2 = make_view(obs2, decision, "snap-global-2")
    repo = FakeRepository([view2, view1])
    history = FakeHistory([obs1, obs2])
    entity_id = view1.active_projection.projection.entity_id
    assert view2.active_projection.projection.entity_id == entity_id

    page1 = service(repo, history).list_entity_projections(
        global_context(), entity_id, now=NOW, limit=1
    )
    assert [r.snapshot_record_id for r in page1.records] == ["snap-global-1"]
    assert page1.has_more is True
    assert page1.next_cursor is not None

    page2 = service(repo, history).list_entity_projections(
        global_context(), entity_id, now=NOW, cursor=page1.next_cursor, limit=1
    )
    assert [r.snapshot_record_id for r in page2.records] == ["snap-global-2"]
    assert page2.has_more is False
    assert page2.next_cursor is None


# -- scope isolation on the query ----------------------------------------


def test_scope_a_cannot_see_scope_b_records():
    obs_a, view_a = private_fixture(USER_A_SCOPE, "snap-a")
    obs_b, view_b = private_fixture(USER_B_SCOPE, "snap-b")
    repo = FakeRepository([view_a, view_b])
    history = FakeHistory([obs_a, obs_b])
    svc = service(repo, history)
    entity_b = view_b.active_projection.projection.entity_id

    # Same provider entity, different scope: A sees nothing of B.
    assert (
        svc.get_by_idempotency_key(
            user_context(USER_A_SCOPE), view_b.snapshot.idempotency_key, now=NOW
        )
        is None
    )
    page = svc.list_entity_projections(
        user_context(USER_A_SCOPE), entity_b, now=NOW
    )
    assert page.records == ()
    assert page.scope == USER_A_SCOPE

    # B still sees its own record, and A sees its own.
    own_b = svc.get_by_idempotency_key(
        user_context(USER_B_SCOPE), view_b.snapshot.idempotency_key, now=NOW
    )
    assert own_b is not None and own_b.scope == USER_B_SCOPE
    own_a = svc.list_entity_projections(
        user_context(USER_A_SCOPE),
        view_a.active_projection.projection.entity_id,
        now=NOW,
    )
    assert [r.snapshot_record_id for r in own_a.records] == ["snap-a"]


def test_global_principal_cannot_read_private_scope():
    obs_b, view_b = private_fixture(USER_B_SCOPE, "snap-b")
    repo, history = FakeRepository([view_b]), FakeHistory([obs_b])

    result = service(repo, history).get_by_idempotency_key(
        global_context(), view_b.snapshot.idempotency_key, now=NOW
    )

    assert result is None
    assert history.calls == 0


def test_source_grant_filters_records_without_leaking_existence():
    obs, view = global_fixture()
    repo, history = FakeRepository([view]), FakeHistory([obs])
    svc = service(repo, history)
    ungranted = global_context(sources={"nasa_eonet"})

    assert (
        svc.get_by_idempotency_key(
            ungranted, view.snapshot.idempotency_key, now=NOW
        )
        is None
    )
    page = svc.list_entity_projections(
        ungranted, view.active_projection.projection.entity_id, now=NOW
    )
    assert page.records == ()
    # Filtered before the provenance join: evidence is never read.
    assert history.calls == 0


# -- unauthorized principals fail closed, reading nothing -----------------


@pytest.mark.parametrize(
    "bad_context",
    [
        None,
        GLOBAL_SCOPE,  # a bare scope is a filter, not authorization
        "global",
        {"scope": "global"},
        global_context(
            issued_at=NOW - timedelta(hours=2),
            expires_at=NOW - timedelta(hours=1),
        ),  # expired
        global_context(
            issued_at=NOW + timedelta(hours=1),
            expires_at=NOW + timedelta(hours=2),
        ),  # not yet valid
        global_context(sources=set()),  # no source grant
    ],
)
def test_unauthorized_principal_fails_closed_without_reading(bad_context):
    obs, view = global_fixture()
    repo, history = FakeRepository([view]), FakeHistory([obs])
    svc = service(repo, history)

    with pytest.raises(WorldModelQueryNotAuthorized):
        svc.get_by_idempotency_key(
            bad_context, view.snapshot.idempotency_key, now=NOW
        )
    with pytest.raises(WorldModelQueryNotAuthorized):
        svc.list_entity_projections(
            bad_context,
            view.active_projection.projection.entity_id,
            now=NOW,
        )

    assert repo.calls == 0
    assert history.calls == 0


def test_principal_from_another_policy_version_fails_closed():
    obs, view = global_fixture()
    repo, history = FakeRepository([view]), FakeHistory([obs])
    bound = WorldModelQueryService(
        repository=repo,
        history=history,
        expected_policy_id=POLICY_ID,
        expected_policy_version=POLICY_VERSION,
    )
    stale = TrustedScopeContext(
        policy_id=POLICY_ID,
        policy_version="v0-revoked",
        principal_id="internal-reader",
        authorization_id="auth:internal-reader",
        scope=GLOBAL_SCOPE,
        authorized_source_ids=frozenset({"usgs_earthquakes"}),
        issued_at=NOW - timedelta(hours=1),
        expires_at=NOW + timedelta(hours=1),
    )

    with pytest.raises(WorldModelQueryNotAuthorized):
        bound.get_by_idempotency_key(stale, view.snapshot.idempotency_key, now=NOW)
    assert repo.calls == 0
    assert history.calls == 0

    # The same bound service accepts a principal under the expected policy.
    result = bound.get_by_idempotency_key(
        global_context(), view.snapshot.idempotency_key, now=NOW
    )
    assert result is not None


def test_naive_now_fails_closed_without_reading():
    obs, view = global_fixture()
    repo, history = FakeRepository([view]), FakeHistory([obs])

    with pytest.raises(ValueError):
        service(repo, history).get_by_idempotency_key(
            global_context(),
            view.snapshot.idempotency_key,
            now=datetime(2026, 12, 26, 12, 0),
        )
    assert repo.calls == 0
    assert history.calls == 0


# -- provenance integrity ---------------------------------------------------


def test_missing_evidence_fails_closed():
    _obs, view = global_fixture()
    repo, history = FakeRepository([view]), FakeHistory([])

    with pytest.raises(WorldModelQueryIntegrityError):
        service(repo, history).get_by_idempotency_key(
            global_context(), view.snapshot.idempotency_key, now=NOW
        )


def test_tampered_evidence_fails_closed():
    obs, view = global_fixture()
    history = FakeHistory([obs])
    history.tampered = obs.model_copy(update={"attributes": {"magnitude": 9.9}})
    repo = FakeRepository([view])

    with pytest.raises(WorldModelQueryIntegrityError):
        service(repo, history).get_by_idempotency_key(
            global_context(), view.snapshot.idempotency_key, now=NOW
        )


def test_repository_scope_leak_fails_closed():
    obs_b, view_b = private_fixture(USER_B_SCOPE, "snap-b")
    repo = FakeRepository([view_b])
    repo.leak_scope = True
    history = FakeHistory([obs_b])

    with pytest.raises(WorldModelQueryIntegrityError):
        service(repo, history).get_by_idempotency_key(
            user_context(USER_A_SCOPE), view_b.snapshot.idempotency_key, now=NOW
        )
    assert history.calls == 0


def test_repository_wrong_page_scope_fails_closed():
    obs, view = global_fixture()
    repo = FakeRepository([view])
    repo.wrong_page_scope = True
    history = FakeHistory([obs])

    with pytest.raises(WorldModelQueryIntegrityError):
        service(repo, history).list_entity_projections(
            global_context(),
            view.active_projection.projection.entity_id,
            now=NOW,
        )


def test_invalid_identifiers_and_limit_rejected_before_reading():
    obs, view = global_fixture()
    repo, history = FakeRepository([view]), FakeHistory([obs])
    svc = service(repo, history)

    with pytest.raises(ValueError):
        svc.get_by_idempotency_key(global_context(), "not-a-key", now=NOW)
    with pytest.raises(ValueError):
        svc.list_entity_projections(global_context(), "quake-1", now=NOW)
    with pytest.raises(ValueError):
        svc.list_entity_projections(
            global_context(),
            view.active_projection.projection.entity_id,
            now=NOW,
            limit=0,
        )
    assert repo.calls == 0


# -- composition --------------------------------------------------------------


def test_build_service_fails_closed_without_server_admin_client():
    with mock.patch(
        "app.adapters.infrastructure.intelligence."
        "supabase_world_model_repository.SupabaseWorldModelRepository."
        "from_server_admin_client",
        side_effect=RuntimeError("Supabase server admin client is unavailable"),
    ):
        with pytest.raises(RuntimeError):
            build_world_model_query_service()


def test_build_service_composes_server_admin_adapters():
    repository, history = object(), object()
    with mock.patch(
        "app.adapters.infrastructure.intelligence."
        "supabase_world_model_repository.SupabaseWorldModelRepository."
        "from_server_admin_client",
        return_value=repository,
    ), mock.patch(
        "app.adapters.infrastructure.intelligence."
        "supabase_intelligence_history.SupabaseIntelligenceHistoryAdapter."
        "from_server_admin_client",
        return_value=history,
    ):
        svc = build_world_model_query_service()
    assert isinstance(svc, WorldModelQueryService)
    assert svc._repository is repository
    assert svc._history is history
