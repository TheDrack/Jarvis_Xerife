"""Real PostgreSQL/PostgREST integration for WorldModelRepository.persist.

Proves the transactional semantics of public.world_model_persist against
a disposable PostgreSQL 16 + PostgREST with the ADR-004, World Model
schema and persist RPC migrations applied, through the real supabase-py
client -- the exact path production uses. Runs in the
ledger-postgres-e2e CI job; skips when the disposable services are not
configured (same env contract as the ADR-004 E2E module).
"""

from __future__ import annotations

import os
from datetime import datetime, timedelta, timezone

import pytest
from sqlalchemy import create_engine, text

from app.adapters.infrastructure.intelligence.supabase_world_model_repository import (
    SupabaseWorldModelRepository,
)
from app.domain.intelligence.source_scope_policy import (
    ScopeClass,
    ScopeReference,
)
from app.domain.intelligence.world_model_repository import (
    WorldModelPersistStatus,
)
from tests.adapters.infrastructure.intelligence.test_supabase_world_model_repository import (
    make_write,
)

PG_URL_ENV = "JARVIS_TASK_QUEUE_E2E_POSTGRES_URL"
POSTGREST_URL_ENV = "JARVIS_INTELLIGENCE_E2E_POSTGREST_URL"
POSTGREST_JWT_SECRET_ENV = "JARVIS_INTELLIGENCE_E2E_POSTGREST_JWT_SECRET"


def _normalize_pg_url(url: str) -> str:
    if url.startswith("postgres://"):
        return "postgresql+psycopg2://" + url[len("postgres://"):]
    if url.startswith("postgresql://"):
        return "postgresql+psycopg2://" + url[len("postgresql://"):]
    return url


def _service_role_jwt(secret: str) -> str:
    import jwt

    now = datetime.now(timezone.utc)
    return jwt.encode(
        {"role": "service_role", "iat": now, "exp": now + timedelta(hours=1)},
        secret,
        algorithm="HS256",
    )


def _real_supabase_client(postgrest_url: str, service_jwt: str):
    from postgrest import SyncPostgrestClient
    from supabase import create_client

    client = create_client(postgrest_url, service_jwt)
    client._postgrest = SyncPostgrestClient(
        postgrest_url,
        headers={
            "apikey": service_jwt,
            "Authorization": f"Bearer {service_jwt}",
        },
        schema="public",
    )
    return client


def _truncate(engine) -> None:
    with engine.begin() as conn:
        conn.execute(
            text(
                "TRUNCATE public.world_model_active_projections, "
                "public.world_model_projections, "
                "public.world_model_snapshots, "
                "public.intelligence_observation_snapshots CASCADE"
            )
        )


@pytest.fixture()
def pg_e2e():
    pg_url = os.environ.get(PG_URL_ENV, "").strip()
    postgrest_url = os.environ.get(POSTGREST_URL_ENV, "").strip()
    jwt_secret = os.environ.get(POSTGREST_JWT_SECRET_ENV, "").strip()
    if not pg_url or not postgrest_url or not jwt_secret:
        pytest.skip(
            f"{PG_URL_ENV}, {POSTGREST_URL_ENV} and "
            f"{POSTGREST_JWT_SECRET_ENV} must all be set; this module needs "
            "a disposable PostgreSQL with the ADR-004, World Model schema "
            "and persist RPC migrations applied and a disposable PostgREST "
            "in front of it. CI jobs without them skip these tests."
        )
    try:
        from supabase import create_client  # noqa: F401
        import jwt  # noqa: F401
    except ImportError:
        pytest.fail(
            "supabase-py/PyJWT not installed; the ledger-postgres-e2e CI "
            "job installs them for this module."
        )
    engine = create_engine(_normalize_pg_url(pg_url), pool_pre_ping=True)
    try:
        with engine.connect() as conn:
            conn.execute(text("select 1")).scalar_one()
            fn_exists = (
                conn.execute(
                    text(
                        "select count(*) from pg_proc "
                        "where proname = 'world_model_persist'"
                    )
                ).scalar_one()
                > 0
            )
    except Exception as exc:
        engine.dispose()
        pytest.fail(f"Postgres E2E database at {PG_URL_ENV} is not usable: {exc!r}")
    if not fn_exists:
        engine.dispose()
        pytest.fail(
            "Postgres E2E database is missing world_model_persist "
            "(apply the World Model migrations first)"
        )
    _truncate(engine)
    client = _real_supabase_client(postgrest_url, _service_role_jwt(jwt_secret))
    adapter = SupabaseWorldModelRepository(client, lock_timeout_ms=500)
    yield engine, adapter
    _truncate(engine)
    engine.dispose()


def _active_version(engine, snapshot_record_id: str) -> str | None:
    with engine.connect() as conn:
        return conn.execute(
            text(
                "select projector_version from "
                "public.world_model_active_projections "
                "where snapshot_record_id = :id"
            ),
            {"id": snapshot_record_id},
        ).scalar_one_or_none()


def _counts(engine) -> dict[str, int]:
    with engine.connect() as conn:
        return {
            table: conn.execute(
                text(f"select count(*) from public.{table}")
            ).scalar_one()
            for table in (
                "intelligence_observation_snapshots",
                "world_model_snapshots",
                "world_model_projections",
                "world_model_active_projections",
            )
        }


def test_persist_insert_then_duplicate_replay(pg_e2e):
    engine, adapter = pg_e2e
    write = make_write()

    first = adapter.persist(write)
    assert first.status is WorldModelPersistStatus.INSERTED
    assert first.snapshot_inserted and first.projection_inserted
    assert _counts(engine) == {
        "intelligence_observation_snapshots": 1,
        "world_model_snapshots": 1,
        "world_model_projections": 1,
        "world_model_active_projections": 1,
    }
    assert _active_version(engine, first.snapshot_record.record_id) == "v1"

    replay = adapter.persist(write)
    assert replay.status is WorldModelPersistStatus.DUPLICATE
    assert not replay.snapshot_inserted and not replay.projection_inserted
    assert replay.snapshot_record.record_id == first.snapshot_record.record_id
    assert replay.projection_record.record_id == first.projection_record.record_id
    assert _counts(engine)["world_model_projections"] == 1


def test_persist_conflict_same_event_different_content(pg_e2e):
    engine, adapter = pg_e2e
    first = adapter.persist(make_write())
    assert first.status is WorldModelPersistStatus.INSERTED

    conflicting = make_write(attributes={"speed_mps": 999.0})
    assert conflicting.idempotency_key == make_write().idempotency_key
    assert conflicting.source_snapshot_hash != make_write().source_snapshot_hash

    result = adapter.persist(conflicting)
    assert result.status is WorldModelPersistStatus.IDEMPOTENCY_CONFLICT
    assert result.snapshot_record is None
    counts = _counts(engine)
    # Conflicting evidence variant is preserved in ADR-004 history, but
    # no second claim or projection is written.
    assert counts["intelligence_observation_snapshots"] == 2
    assert counts["world_model_snapshots"] == 1
    assert counts["world_model_projections"] == 1


def test_persist_reprojected_activates_and_replay_never_moves_pointer_back(pg_e2e):
    engine, adapter = pg_e2e
    first = adapter.persist(make_write(projector_version="v1"))
    snapshot_id = first.snapshot_record.record_id

    upgraded = adapter.persist(make_write(projector_version="v2"))
    assert upgraded.status is WorldModelPersistStatus.REPROJECTED
    assert not upgraded.snapshot_inserted and upgraded.projection_inserted
    assert upgraded.snapshot_record.record_id == snapshot_id
    assert _active_version(engine, snapshot_id) == "v2"
    assert _counts(engine)["world_model_projections"] == 2

    replay_v1 = adapter.persist(make_write(projector_version="v1"))
    assert replay_v1.status is WorldModelPersistStatus.DUPLICATE
    assert _active_version(engine, snapshot_id) == "v2"


def test_persist_scope_isolation_same_event_two_scopes(pg_e2e):
    engine, adapter = pg_e2e
    user_write = make_write(scope_id="shared-id", scope_class=ScopeClass.USER)
    tenant_write = make_write(scope_id="shared-id", scope_class=ScopeClass.TENANT)

    first = adapter.persist(user_write)
    second = adapter.persist(tenant_write)

    assert first.status is WorldModelPersistStatus.INSERTED
    assert second.status is WorldModelPersistStatus.INSERTED
    assert first.snapshot_record.record_id != second.snapshot_record.record_id
    counts = _counts(engine)
    assert counts["world_model_snapshots"] == 2
    assert counts["world_model_projections"] == 2
    # One evidence row serves both scoped claims.
    assert counts["intelligence_observation_snapshots"] == 1


def test_persist_in_progress_while_claim_transaction_is_open(pg_e2e):
    engine, adapter = pg_e2e
    write = make_write()

    # Hold an uncommitted claim for the same scoped key on a side
    # connection; persist must hit its bounded lock wait instead of
    # blocking forever or double-inserting.
    with engine.connect() as holder:
        trans = holder.begin()
        holder.execute(
            text(
                "INSERT INTO public.intelligence_observation_snapshots "
                "(source_id, observation_id, entity_type, entity_id, "
                " observed_at, content_hash, payload) VALUES "
                "('radar-a', 'radar-a:aircraft-01', 'aircraft', "
                " 'aircraft-01', :observed_at, :hash, '{}')"
            ),
            {
                "observed_at": write.source_snapshot.observed_at,
                "hash": write.source_snapshot_hash,
            },
        )
        holder.execute(
            text(
                "INSERT INTO public.world_model_snapshots "
                "(record_id, scope_class, scope_id, idempotency_key, "
                " content_hash, source_id, entity_type, provider_entity_id, "
                " observed_at, scope_decision, recorded_at) VALUES "
                "('held-claim', :scope_class, :scope_id, :key, :hash, "
                " 'radar-a', 'aircraft', 'aircraft-01', :observed_at, "
                " '{}', clock_timestamp())"
            ),
            {
                "scope_class": write.scope.scope_class.value,
                "scope_id": write.scope.scope_id,
                "key": write.idempotency_key,
                "hash": write.source_snapshot_hash,
                "observed_at": write.source_snapshot.observed_at,
            },
        )

        result = adapter.persist(write)
        assert result.status is WorldModelPersistStatus.IN_PROGRESS
        assert result.retry_after_seconds >= 1

        trans.rollback()

    # After the holder rolls back, the same write inserts cleanly.
    retry = adapter.persist(write)
    assert retry.status is WorldModelPersistStatus.INSERTED


def test_read_paths_are_scope_exact(pg_e2e):
    engine, adapter = pg_e2e
    write = make_write()
    first = adapter.persist(write)
    assert first.status is WorldModelPersistStatus.INSERTED

    view = adapter.get_snapshot_by_idempotency_key(
        write.scope, write.idempotency_key
    )
    assert view is not None
    assert view.snapshot.record_id == first.snapshot_record.record_id
    assert view.active_projection.record_id == first.projection_record.record_id

    active = adapter.get_active_projection(
        write.scope, first.snapshot_record.record_id
    )
    assert active is not None
    assert active.projection.projector_version == "v1"

    other_scope = ScopeReference(
        scope_class=ScopeClass.TENANT, scope_id=write.scope.scope_id
    )
    assert (
        adapter.get_snapshot_by_idempotency_key(
            other_scope, write.idempotency_key
        )
        is None
    )
    assert (
        adapter.get_active_projection(
            other_scope, first.snapshot_record.record_id
        )
        is None
    )


def test_list_snapshots_keyset_pagination(pg_e2e):
    engine, adapter = pg_e2e
    base = make_write()
    entity_id = base.projection.entity_id
    for index in range(3):
        write = make_write()
        # Distinct observed_at per snapshot via attribute-independent
        # event identity: rebuild with shifted observation time.
        snapshot = write.source_snapshot.model_copy(
            update={
                "observed_at": write.source_snapshot.observed_at.replace(
                    minute=index
                )
            }
        )
        from app.domain.intelligence.world_model import WorldModelProjector
        from app.domain.intelligence.world_model_repository import (
            WorldModelWrite,
            canonical_observation_hash,
        )

        projection = WorldModelProjector(
            projector_id="world-model", projector_version="v1"
        ).project(
            snapshot,
            scope_id=write.scope.scope_id,
            snapshot_content_hash=canonical_observation_hash(snapshot),
        )
        result = adapter.persist(
            WorldModelWrite(
                source_snapshot=snapshot,
                projection=projection,
                scope_decision=write.scope_decision,
            )
        )
        assert result.status is WorldModelPersistStatus.INSERTED

    page1 = adapter.list_snapshots(base.scope, entity_id, limit=2)
    assert len(page1.records) == 2
    assert page1.has_more and page1.next_cursor is not None

    page2 = adapter.list_snapshots(
        base.scope, entity_id, cursor=page1.next_cursor, limit=2
    )
    assert len(page2.records) == 1
    assert not page2.has_more and page2.next_cursor is None

    seen = [v.snapshot.record_id for v in page1.records + page2.records]
    assert len(set(seen)) == 3


def test_promote_projection_cas_outcomes(pg_e2e):
    from app.domain.intelligence.world_model_repository import (
        WorldModelPromotionCommand,
        WorldModelPromotionStatus,
    )

    engine, adapter = pg_e2e
    first = adapter.persist(make_write(projector_version="v1"))
    snapshot_id = first.snapshot_record.record_id
    v2_write = make_write(projector_version="v2")

    def command(expected, replacement=None, decision=None):
        return WorldModelPromotionCommand(
            snapshot_record_id=snapshot_id,
            scope_decision=decision or v2_write.scope_decision,
            expected_projector_version=expected,
            replacement=replacement or v2_write.projection,
        )

    # Stale expectation: conflict reports the real current version.
    conflict = adapter.promote_projection(command("v9"))
    assert conflict.status is WorldModelPromotionStatus.VERSION_CONFLICT
    assert conflict.current_projector_version == "v1"
    assert _active_version(engine, snapshot_id) == "v1"

    # Correct expectation: promoted, prior version preserved.
    promoted = adapter.promote_projection(command("v1"))
    assert promoted.status is WorldModelPromotionStatus.PROMOTED
    assert promoted.current_projector_version == "v2"
    assert _active_version(engine, snapshot_id) == "v2"
    assert _counts(engine)["world_model_projections"] == 2

    # Re-promoting the same replacement back is a pointer move only.
    back = adapter.promote_projection(
        command("v2", replacement=make_write(projector_version="v1").projection)
    )
    assert back.status is WorldModelPromotionStatus.PROMOTED
    assert _active_version(engine, snapshot_id) == "v1"
    assert _counts(engine)["world_model_projections"] == 2

    # Unknown snapshot in scope: not_found.
    missing = WorldModelPromotionCommand(
        snapshot_record_id="no-such-record",
        scope_decision=v2_write.scope_decision,
        expected_projector_version="v1",
        replacement=v2_write.projection,
    )
    assert (
        adapter.promote_projection(missing).status
        is WorldModelPromotionStatus.NOT_FOUND
    )

    # Replacement describing different content: rejected, pointer intact.
    alien = make_write(
        projector_version="v3", attributes={"speed_mps": 1.0}
    )
    rejected = adapter.promote_projection(
        command("v1", replacement=alien.projection)
    )
    assert rejected.status is WorldModelPromotionStatus.REJECTED
    assert _active_version(engine, snapshot_id) == "v1"

# ---------------------------------------------------------------------------
# ADR-007 §5 acceptance gaps (items 2, 5, 10, 11, 12), same disposable
# PostgreSQL/PostgREST fixture above. Item 10 drops derived rows only in
# the disposable database and replays the ADR-004 evidence; record ids
# are deterministic, so the rebuild reproduces the same IDs.
# ---------------------------------------------------------------------------

import os as _os
from hashlib import sha256 as _sha256

from app.adapters.infrastructure.intelligence.supabase_world_model_repository import (  # noqa: E501
    WorldModelPersistenceError,
)
from app.domain.intelligence.contracts import (
    IntelligenceEvidence as _Evidence,
)
from app.domain.intelligence.contracts import (
    IntelligenceObservation as _Observation,
)
from app.domain.intelligence.source_scope_policy import (
    ScopeDecisionReason as _Reason,
)
from app.domain.intelligence.source_scope_policy import (
    ScopeDecisionStatus as _Status,
)
from app.domain.intelligence.source_scope_policy import (
    SourceScopeDecision as _Decision,
)
from app.domain.intelligence.source_scope_policy import (
    VisibilityClass as _Visibility,
)
from app.domain.intelligence.world_model import (
    CanonicalIdentityClaim as _Claim,
)
from app.domain.intelligence.world_model import (
    WorldModelProjector as _Projector,
)
from app.domain.intelligence.world_model_repository import (
    WorldModelWrite as _Write,
)
from app.domain.intelligence.world_model_repository import (
    canonical_observation_hash as _hash,
)

_ACCEPT_NOW = datetime(2026, 12, 12, 17, 0, tzinfo=timezone.utc)
SHARED_NAMESPACE = "icao24"


def make_source_write(
    *,
    source_id: str,
    provider_entity_id: str,
    observed_at: datetime = _ACCEPT_NOW,
    claim: _Claim | None = None,
    projector_version: str = "v1",
    scope_id: str = "user_opaque_01",
) -> _Write:
    snapshot = _Observation(
        observation_id=f"{source_id}:{provider_entity_id}",
        source_id=source_id,
        entity_type="aircraft",
        entity_id=provider_entity_id,
        observed_at=observed_at,
        attributes={"speed_mps": 120.5},
        evidence=(
            _Evidence(
                source_id=source_id,
                source_name=source_id,
                url=f"https://{source_id}.example/aircraft/01",
                collected_at=observed_at,
                license_or_terms="fixture",
            ),
        ),
    )
    decision = _Decision(
        status=_Status.AUTHORIZED,
        reason=_Reason.CLASSIFIED,
        source_id=source_id,
        scope=ScopeReference(
            scope_class=ScopeClass.USER, scope_id=scope_id
        ),
        visibility=_Visibility.PRIVATE,
        projection_allowed=True,
        retention_policy_id="retention-90d",
        sensitivity_class="personal",
        policy_id="jarvis.source-scope",
        policy_version="v1",
        shared_identity_namespaces=(
            frozenset({SHARED_NAMESPACE}) if claim else frozenset()
        ),
    )
    projector = _Projector(
        projector_id="world-model",
        projector_version=projector_version,
        shared_identity_namespaces=frozenset({SHARED_NAMESPACE}),
    )
    projection = projector.project(
        snapshot,
        scope_id=scope_id,
        snapshot_content_hash=_hash(snapshot),
        identity_claim=claim,
    )
    return _Write(
        source_snapshot=snapshot,
        projection=projection,
        scope_decision=decision,
    )


def shared_claim() -> _Claim:
    return _Claim(
        namespace=SHARED_NAMESPACE,
        key_digest=_sha256(b"abc123").hexdigest(),
        method="icao24-normalized",
        version="1",
    )


def test_two_sources_one_canonical_key_one_entity_two_evidences(pg_e2e):
    """ADR-007 §5 item 2, persisted and listed through the scoped query."""
    engine, adapter = pg_e2e
    claim = shared_claim()
    write_a = make_source_write(
        source_id="radar-a", provider_entity_id="a-01", claim=claim
    )
    write_b = make_source_write(
        source_id="radar-b",
        provider_entity_id="b-99",
        observed_at=_ACCEPT_NOW + timedelta(minutes=1),
        claim=claim,
    )

    first = adapter.persist(write_a)
    second = adapter.persist(write_b)
    assert first.status is WorldModelPersistStatus.INSERTED
    assert second.status is WorldModelPersistStatus.INSERTED

    # One entity/identity, two distinct evidence snapshots.
    assert (
        first.projection_record.projection.entity_id
        == second.projection_record.projection.entity_id
    )
    assert (
        first.projection_record.projection.identity_id
        == second.projection_record.projection.identity_id
    )
    assert first.snapshot_record.record_id != second.snapshot_record.record_id
    counts = _counts(engine)
    assert counts["intelligence_observation_snapshots"] == 2
    assert counts["world_model_snapshots"] == 2
    assert counts["world_model_projections"] == 2

    page = adapter.list_snapshots(
        write_a.scope, first.projection_record.projection.entity_id, limit=10
    )
    assert [view.snapshot.source_reference.source_id for view in page.records] == [
        "radar-a",
        "radar-b",
    ]
    assert {
        view.active_projection.projection.entity_id for view in page.records
    } == {first.projection_record.projection.entity_id}


def test_late_observation_preserves_history_without_regression(pg_e2e):
    """ADR-007 §5 item 5: out-of-order arrival never moves state back."""
    engine, adapter = pg_e2e
    newer = make_source_write(
        source_id="radar-a",
        provider_entity_id="aircraft-01",
        observed_at=_ACCEPT_NOW + timedelta(hours=1),
    )
    older = make_source_write(
        source_id="radar-a",
        provider_entity_id="aircraft-01",
        observed_at=_ACCEPT_NOW,
    )

    first = adapter.persist(newer)
    assert first.status is WorldModelPersistStatus.INSERTED
    late = adapter.persist(older)
    assert late.status is WorldModelPersistStatus.INSERTED

    counts = _counts(engine)
    assert counts["intelligence_observation_snapshots"] == 2
    assert counts["world_model_snapshots"] == 2

    page = adapter.list_snapshots(
        newer.scope, first.projection_record.projection.entity_id, limit=10
    )
    # History is complete and ordered by observed_at, not arrival.
    assert [view.snapshot.source_reference.observed_at for view in page.records] == [
        _ACCEPT_NOW,
        _ACCEPT_NOW + timedelta(hours=1),
    ]
    # The newer snapshot's active pointer is untouched by the late one.
    active = adapter.get_active_projection(
        newer.scope, first.snapshot_record.record_id
    )
    assert active.record_id == first.projection_record.record_id

    # Replaying the newer write after the late one is a pure duplicate.
    replay = adapter.persist(newer)
    assert replay.status is WorldModelPersistStatus.DUPLICATE
    assert _counts(engine)["world_model_projections"] == 2


def test_failure_after_history_then_replay_completes_without_duplication(
    pg_e2e,
):
    """ADR-007 §5 item 11, chained: history persisted, projection missing,
    replay completes exactly once."""
    engine, adapter = pg_e2e
    write = make_source_write(
        source_id="radar-a", provider_entity_id="aircraft-01"
    )
    snapshot = write.source_snapshot

    # Simulate the crash window: the ADR-004 evidence row committed,
    # the scoped claim/projection never landed.
    with engine.begin() as conn:
        conn.execute(
            text(
                "INSERT INTO public.intelligence_observation_snapshots "
                "(source_id, observation_id, entity_type, entity_id, "
                " observed_at, content_hash, payload) VALUES "
                "(:source_id, :observation_id, :entity_type, :entity_id, "
                " :observed_at, :hash, CAST(:payload AS jsonb))"
            ),
            {
                "source_id": snapshot.source_id,
                "observation_id": snapshot.observation_id,
                "entity_type": snapshot.entity_type,
                "entity_id": snapshot.entity_id,
                "observed_at": snapshot.observed_at,
                "hash": write.source_snapshot_hash,
                "payload": snapshot.model_dump_json(),
            },
        )
    assert _counts(engine) == {
        "intelligence_observation_snapshots": 1,
        "world_model_snapshots": 0,
        "world_model_projections": 0,
        "world_model_active_projections": 0,
    }

    replay = adapter.persist(write)
    assert replay.status is WorldModelPersistStatus.INSERTED
    assert _counts(engine) == {
        "intelligence_observation_snapshots": 1,
        "world_model_snapshots": 1,
        "world_model_projections": 1,
        "world_model_active_projections": 1,
    }

    again = adapter.persist(write)
    assert again.status is WorldModelPersistStatus.DUPLICATE
    assert again.snapshot_record.record_id == replay.snapshot_record.record_id
    assert (
        again.projection_record.record_id
        == replay.projection_record.record_id
    )
    assert _counts(engine)["world_model_projections"] == 1


def _role_client(role: str):
    import jwt

    postgrest_url = _os.environ[POSTGREST_URL_ENV].strip()
    secret = _os.environ[POSTGREST_JWT_SECRET_ENV].strip()
    now = datetime.now(timezone.utc)
    token = jwt.encode(
        {"role": role, "iat": now, "exp": now + timedelta(hours=1)},
        secret,
        algorithm="HS256",
    )
    return _real_supabase_client(postgrest_url, token)


@pytest.mark.parametrize("role", ["anon", "authenticated"])
def test_insufficient_grants_fail_closed(pg_e2e, role):
    """ADR-007 §5 item 12: no admin client, no public fallback."""
    engine, adapter = pg_e2e
    write = make_source_write(
        source_id="radar-a", provider_entity_id="aircraft-01"
    )
    assert adapter.persist(write).status is WorldModelPersistStatus.INSERTED

    unprivileged = SupabaseWorldModelRepository(
        _role_client(role), lock_timeout_ms=500
    )
    with pytest.raises(WorldModelPersistenceError):
        unprivileged.persist(write)
    with pytest.raises(WorldModelPersistenceError):
        unprivileged.get_snapshot_by_idempotency_key(
            write.scope, write.idempotency_key
        )
    with pytest.raises(WorldModelPersistenceError):
        unprivileged.list_snapshots(
            write.scope, write.projection.entity_id, limit=10
        )

    # Nothing leaked or changed through the unprivileged path.
    assert _counts(engine) == {
        "intelligence_observation_snapshots": 1,
        "world_model_snapshots": 1,
        "world_model_projections": 1,
        "world_model_active_projections": 1,
    }


def test_integral_rebuild_reproduces_same_ids_and_active_projection(pg_e2e):
    """ADR-007 §5 item 10: drop projections/pointers (and claims) in the
    disposable database, replay all ADR-004 evidence, same IDs."""
    engine, adapter = pg_e2e
    claim = shared_claim()
    writes = [
        make_source_write(
            source_id="radar-a", provider_entity_id="a-01", claim=claim
        ),
        make_source_write(
            source_id="radar-b",
            provider_entity_id="b-99",
            observed_at=_ACCEPT_NOW + timedelta(minutes=1),
            claim=claim,
        ),
        make_source_write(
            source_id="radar-a",
            provider_entity_id="aircraft-02",
            observed_at=_ACCEPT_NOW + timedelta(minutes=2),
        ),
    ]
    before = [adapter.persist(write) for write in writes]
    assert all(
        result.status is WorldModelPersistStatus.INSERTED
        for result in before
    )
    before_ids = [
        (
            result.snapshot_record.record_id,
            result.projection_record.record_id,
            result.projection_record.projection.entity_id,
            result.projection_record.projection.identity_id,
        )
        for result in before
    ]
    counts_before = _counts(engine)

    # Disaster in the disposable database only: every derived row is
    # gone, the ADR-004 evidence of record remains.
    with engine.begin() as conn:
        conn.execute(
            text(
                "TRUNCATE public.world_model_active_projections, "
                "public.world_model_projections, "
                "public.world_model_snapshots CASCADE"
            )
        )
    counts_dropped = _counts(engine)
    assert counts_dropped["intelligence_observation_snapshots"] == 3
    assert counts_dropped["world_model_snapshots"] == 0
    assert counts_dropped["world_model_projections"] == 0
    assert counts_dropped["world_model_active_projections"] == 0

    # Integral replay of the evidence, in reverse arrival order.
    after = [adapter.persist(write) for write in reversed(writes)]
    assert all(
        result.status is WorldModelPersistStatus.INSERTED
        for result in after
    )
    after_ids = [
        (
            result.snapshot_record.record_id,
            result.projection_record.record_id,
            result.projection_record.projection.entity_id,
            result.projection_record.projection.identity_id,
        )
        for result in reversed(after)
    ]
    assert after_ids == before_ids
    assert _counts(engine) == counts_before

    # The active projection per snapshot is the rebuilt one, same id.
    for write, result in zip(writes, before):
        active = adapter.get_active_projection(
            write.scope, result.snapshot_record.record_id
        )
        assert active is not None
        assert active.record_id == result.projection_record.record_id
        assert active.projection.projector_version == "v1"

    # A second integral replay is a pure duplicate set.
    replay = [adapter.persist(write) for write in writes]
    assert all(
        result.status is WorldModelPersistStatus.DUPLICATE
        for result in replay
    )
    assert _counts(engine) == counts_before


# ---------------------------------------------------------------------------
# WM-FACT-LINKS-01 slice 3: fact-links persistence proof.
#
# The migration is applied here, inside the disposable database, because
# the CI workflow applies a fixed migration list and this unit must not
# touch the workflow. Applying it in production is a separate owner
# gate; this proof is what goes to that gate.
# ---------------------------------------------------------------------------

FACT_LINKS_MIGRATION = (
    "supabase/migrations/20261226193000_fact_links_persistence.sql"
)
FACT_LINKS_CHAIN_MIGRATION = (
    "supabase/migrations/20261227140000_fact_links_source_chain.sql"
)
FACT_LINKS_TABLES = (
    "world_link_evaluations",
    "world_relations",
    "world_change_events",
    "world_assertions",
    "world_sources",
)


@pytest.fixture()
def fact_links_e2e(pg_e2e):
    import pathlib
    import time

    engine, _adapter = pg_e2e
    sql = pathlib.Path(FACT_LINKS_MIGRATION).read_text(encoding="utf-8")
    chain_sql = pathlib.Path(FACT_LINKS_CHAIN_MIGRATION).read_text(
        encoding="utf-8"
    )
    with engine.begin() as conn:
        conn.exec_driver_sql(sql)
        # Source-chain columns (owner gate pending in production;
        # disposable proof here, same pattern as slice 3).
        conn.exec_driver_sql(chain_sql)
        conn.execute(
            text(
                "TRUNCATE public.world_link_evaluations, "
                "public.world_relations, public.world_change_events, "
                "public.world_assertions, public.world_sources CASCADE"
            )
        )
        # PostgREST must see the new tables.
        conn.execute(text("NOTIFY pgrst, 'reload schema'"))
    postgrest_url = os.environ[POSTGREST_URL_ENV].strip()
    client = _real_supabase_client(
        postgrest_url, _service_role_jwt(os.environ[POSTGREST_JWT_SECRET_ENV])
    )
    from app.adapters.infrastructure.intelligence.supabase_fact_links_store import (
        SupabaseFactLinksStore,
    )

    store = SupabaseFactLinksStore(client)
    # Schema-cache reload is asynchronous; wait until the table answers.
    deadline = time.monotonic() + 15
    while True:
        try:
            store.load_sources()
            break
        except Exception:
            if time.monotonic() > deadline:
                raise
            time.sleep(0.5)
    yield engine, store
    with engine.begin() as conn:
        conn.execute(
            text(
                "TRUNCATE public.world_link_evaluations, "
                "public.world_relations, public.world_change_events, "
                "public.world_assertions, public.world_sources CASCADE"
            )
        )


def _fact_links_counts(engine) -> dict[str, int]:
    with engine.connect() as conn:
        return {
            table: conn.execute(
                text(f"select count(*) from public.{table}")
            ).scalar_one()
            for table in FACT_LINKS_TABLES
        }


def test_fact_links_ingestion_persists_and_replay_is_duplicate(fact_links_e2e):
    from app.application.services.news_fact_ingestion import NewsFactIngestor

    engine, store = fact_links_e2e
    now = datetime(2026, 12, 26, 15, 0, tzinfo=timezone.utc)
    ingestor = NewsFactIngestor()
    result = ingestor.ingest_briefing(
        {
            "topics": [
                {
                    "id": "economia",
                    "items": [
                        {
                            "title": "Ibovespa fecha em alta de 1,24% e renova recorde",
                            "source": "Valor Econômico",
                            "url": "https://news.google.com/rss/articles/abc",
                            "published_at": "2026-12-26T14:30:00+00:00",
                        },
                        {
                            "title": "Petróleo sobe para US$ 82,40 com tensão no Oriente Médio",
                            "source": "Agência Estado",
                            "url": "https://news.google.com/rss/articles/def",
                            "published_at": "2026-12-26T14:35:00+00:00",
                        },
                    ],
                },
                {
                    "id": "clima",
                    "items": [
                        {
                            "title": "INMET emite alerta vermelho de chuva para Santa Catarina",
                            "source": "G1",
                            "url": "https://news.google.com/rss/articles/ghi",
                            "published_at": "2026-12-26T14:40:00+00:00",
                        }
                    ],
                },
            ]
        },
        observed_at=now,
    )
    assert result.assertions, "fixtures must produce assertions"
    first = store.persist_ingestion(
        sources=ingestor.sources,
        assertions=result.assertions,
        scope_id=ingestor.scope_id,
        now=now,
    )
    assert first["assertions"] == len(result.assertions)
    counts = _fact_links_counts(engine)
    assert counts["world_assertions"] == len(result.assertions)
    assert counts["world_sources"] == len(ingestor.sources)
    # New dynamic sources start unknown/quarantined at B1 0.20 and
    # sustain nothing, so no change event is derived from them.
    assert counts["world_change_events"] == 0
    for source in store.load_sources():
        assert source.quarantined is True
        assert source.reliability.value == 0.20

    replay = store.persist_ingestion(
        sources=ingestor.sources,
        assertions=result.assertions,
        scope_id=ingestor.scope_id,
        now=now,
    )
    assert replay["assertions"] == 0
    assert _fact_links_counts(engine) == counts

    # Reconstruction from the tables reproduces ids and state.
    projection = store.rebuild_projection(ingestor.scope_id, now=now)
    assert set(projection.assertion_ids) == {
        a.assertion_id for a in result.assertions
    }


def test_fact_links_change_event_relation_and_evaluation_persist(fact_links_e2e):
    from app.domain.intelligence.contracts import (
        ConfidenceDimension,
        ObservationConfidenceProfile,
    )
    from app.domain.intelligence.fact_links import (
        Assertion,
        AssertionValue,
        LinkEvaluation,
        LinkEvaluationResult,
        Relation,
        RelationType,
        SourceClass,
        SourceRecord,
        project_assertions,
    )

    engine, store = fact_links_e2e
    t0 = datetime(2026, 12, 26, 12, 0, tzinfo=timezone.utc)
    t1 = datetime(2026, 12, 26, 13, 0, tzinfo=timezone.utc)
    now = datetime(2026, 12, 26, 15, 0, tzinfo=timezone.utc)
    official = SourceRecord(
        source_id="src:example.gov.br",
        domain="example.gov.br",
        source_class=SourceClass.OFFICIAL,
        first_seen_at=t0,
        last_seen_at=t1,
        quarantined=False,
    )
    profile = ObservationConfidenceProfile(
        source_reliability=ConfidenceDimension(
            value=0.90, method="source-class-default", version="1"
        ),
        observation_confidence=ConfidenceDimension(
            value=1.0, method="extraction-completeness", version="1"
        ),
    )

    def _assertion(value: float, when: datetime, key: str) -> Assertion:
        return Assertion(
            scope_id="global:public-news",
            entity_id="commodity:petroleo",
            predicate="price",
            value=AssertionValue(number=value, unit="USD"),
            valid_from=when,
            observed_at=when,
            source_id=official.source_id,
            evidence_ref=f"news-observation:{key}",
            confidence=profile,
            projector_id="deterministic-headline-extraction",
            projector_version="1",
            idempotency_key=key,
        )

    assertions = (_assertion(80.0, t0, "oil-80"), _assertion(82.4, t1, "oil-824"))
    relation = Relation(
        scope_id="global:public-news",
        subject_ref="entity:guerra-oriente-medio",
        relation_type=RelationType.AFFECTS_CANDIDATE,
        object_ref="commodity:petroleo",
        method="precedence-window",
        method_version="1",
        evidence_refs=(assertions[1].evidence_ref,),
        window_start=t0,
        window_end=t1,
        confidence=profile,
        idempotency_key="rel-war-oil-1",
    )
    evaluation = LinkEvaluation(
        scope_id="global:public-news",
        subject_refs=("commodity:petroleo", "index:ibovespa"),
        window_start=t0,
        window_end=t1,
        sources_checked=(official.source_id,),
        coverage=0.5,
        method="coverage-check",
        method_version="1",
        result=LinkEvaluationResult.NO_LINK_FOUND,
        evaluated_at=now,
        idempotency_key="eval-oil-ibov-1",
    )
    first = store.persist_ingestion(
        sources=(official,),
        assertions=assertions,
        scope_id="global:public-news",
        now=now,
        relations=(relation,),
        evaluations=(evaluation,),
    )
    assert first["assertions"] == 2
    assert first["change_events"] == 2  # none->80, 80->82.4
    assert first["relations"] == 1
    assert first["link_evaluations"] == 1

    replay = store.persist_ingestion(
        sources=(official,),
        assertions=assertions,
        scope_id="global:public-news",
        now=now,
        relations=(relation,),
        evaluations=(evaluation,),
    )
    assert replay["assertions"] == 0
    assert replay["change_events"] == 0
    assert replay["relations"] == 0
    assert replay["link_evaluations"] == 0

    # Reconstruction reproduces the same projection and event ids.
    expected = project_assertions(
        assertions,
        scope_id="global:public-news",
        now=now,
        sustaining_source_ids=frozenset({official.source_id}),
    )
    rebuilt = store.rebuild_projection("global:public-news", now=now)
    assert rebuilt.assertion_ids == expected.assertion_ids
    assert [e.change_event_id for e in rebuilt.change_events] == [
        e.change_event_id for e in expected.change_events
    ]
    assert rebuilt.current_state == expected.current_state
    # Decision 27/12/2026: both active, incompatible values =
    # contradiction, no silent winner by newer valid_from.
    assert rebuilt.current_state[0].vigente_assertion_id is None
    assert rebuilt.current_state[0].contradicted is True


def test_fact_links_grants_fail_closed(fact_links_e2e):
    engine, _store = fact_links_e2e
    append_only = (
        "world_assertions",
        "world_change_events",
        "world_relations",
        "world_link_evaluations",
    )
    with engine.connect() as conn:
        for role in ("anon", "authenticated"):
            for table in FACT_LINKS_TABLES:
                for statement in (
                    f"select count(*) from public.{table}",
                    f"insert into public.{table} default values",
                ):
                    with pytest.raises(Exception):
                        with conn.begin_nested():
                            conn.execute(text(f"set local role {role}"))
                            conn.execute(text(statement))
        # service_role: append-only means no UPDATE/DELETE/TRUNCATE,
        # even though Supabase default privileges would grant them.
        for table in append_only:
            for statement in (
                f"update public.{table} set scope_id = scope_id",
                f"delete from public.{table}",
                f"truncate public.{table}",
            ):
                with pytest.raises(Exception):
                    with conn.begin_nested():
                        conn.execute(text("set local role service_role"))
                        conn.execute(text(statement))
        # world_sources is mutable for counters, but never deletable.
        with pytest.raises(Exception):
            with conn.begin_nested():
                conn.execute(text("set local role service_role"))
                conn.execute(text("delete from public.world_sources"))


def test_fact_links_source_chain_columns_roundtrip_and_constraint(fact_links_e2e):
    """Chain columns persist declared/unknown and the DB enforces
    consistency, not only the domain contract (Claude test f)."""
    from app.application.services.news_fact_ingestion import (
        ChainPolicyEntry,
        NewsFactIngestor,
        SourceChainPolicy,
    )
    from app.domain.intelligence.fact_links import ChainStatus

    engine, store = fact_links_e2e
    now = datetime(2026, 12, 27, 13, 0, tzinfo=timezone.utc)
    policy = SourceChainPolicy(
        version="2",
        entries={
            "agenciaestado.com.br": ChainPolicyEntry(
                chain_id="chain:agencia-estado",
                evidence_ref="ledger:claude-source-chain-review-2026-12-27",
            )
        },
    )
    ingestor = NewsFactIngestor(chain_policy=policy)
    ingestor.ingest_items(
        [
            (
                "economia",
                {
                    "title": "Ibovespa sobe 1,24% hoje",
                    "source": "Agência Estado",
                    "url": "https://agenciaestado.com.br/a",
                },
            ),
            (
                "economia",
                {
                    "title": "Dólar cai 0,50% hoje",
                    "source": "Desconhecido",
                    "url": "https://desconhecido.example/b",
                },
            ),
        ],
        observed_at=now,
    )
    store.upsert_sources(ingestor.sources)
    loaded = {s.domain: s for s in store.load_sources()}
    declared = loaded["agenciaestado.com.br"]
    assert declared.chain_id == "chain:agencia-estado"
    assert declared.chain_status is ChainStatus.DECLARED
    assert declared.chain_version == "2"
    unknown = loaded["desconhecido.example"]
    assert unknown.chain_id is None
    assert unknown.chain_status is ChainStatus.UNKNOWN

    # Declared without method/version is refused by the database.
    import pytest as _pytest
    from sqlalchemy.exc import IntegrityError

    with _pytest.raises(IntegrityError):
        with engine.begin() as conn:
            conn.execute(
                text(
                    "insert into public.world_sources "
                    "(source_id, domain, source_class, quarantined, "
                    "first_seen_at, last_seen_at, chain_id, chain_status) "
                    "values ('src:bad.example', 'bad.example', 'unknown', "
                    "true, now(), now(), 'chain:bad', 'declared')"
                )
            )


def test_fact_links_sensitive_identity_hmac_gate_and_rotation(fact_links_e2e):
    """WM-FACT-LINKS-IDENTITY-HMAC-WIRING-01 on disposable PostgreSQL.

    Sensitive identifiers persist only as HMAC canonical keys with an
    explicit key version; a store without key material denies the
    batch and writes nothing; replay is a duplicate; old-key
    retirement requires the complete re-hash proof read from storage.
    Test keys only -- no production secret.
    """
    from app.adapters.infrastructure.intelligence.supabase_fact_links_store import (
        SupabaseFactLinksStore,
    )
    from app.application.services.fact_links_identity import (
        HmacKeyMaterial,
        IdentityDeniedError,
        resolve_sensitive_identity,
    )
    from app.domain.intelligence.fact_links import (
        Assertion,
        AssertionValue,
        SourceClass,
        SourceRecord,
    )

    engine, unkeyed_store = fact_links_e2e
    now = datetime(2027, 1, 2, 12, 0, tzinfo=timezone.utc)
    scope = "global:public-news"
    raw_ids = ("11122233344", "55566677788")
    key_v1 = HmacKeyMaterial(key=b"e2e-test-key-v1", version="v1")
    key_v2 = HmacKeyMaterial(key=b"e2e-test-key-v2", version="v2")
    official = SourceRecord(
        source_id="src:example.gov.br",
        domain="example.gov.br",
        source_class=SourceClass.OFFICIAL,
        first_seen_at=now,
        last_seen_at=now,
        quarantined=False,
    )

    def _assertion(raw: str, key: str) -> Assertion:
        return Assertion(
            scope_id=scope,
            entity_id=f"official-id:{raw}",
            predicate="status",
            value=AssertionValue(text="active"),
            valid_from=now,
            observed_at=now,
            source_id=official.source_id,
            evidence_ref=f"news-observation:{key}",
            projector_id="identity-hmac-e2e",
            projector_version="1",
            idempotency_key=key,
        )

    assertions = tuple(
        _assertion(raw, f"sensitive-{index}")
        for index, raw in enumerate(raw_ids)
    )

    # Missing HMAC key fails closed: denied, and no row in any table.
    with pytest.raises(IdentityDeniedError):
        unkeyed_store.persist_ingestion(
            sources=(official,),
            assertions=assertions,
            scope_id=scope,
            now=now,
        )
    assert all(count == 0 for count in _fact_links_counts(engine).values())

    keyed_store = SupabaseFactLinksStore(
        unkeyed_store._client, hmac_key_material=key_v1
    )
    first = keyed_store.persist_ingestion(
        sources=(official,),
        assertions=assertions,
        scope_id=scope,
        now=now,
    )
    assert first["assertions"] == 2

    # Stored rows carry only canonical keys with explicit version.
    with engine.connect() as conn:
        entity_ids = sorted(
            row[0]
            for row in conn.execute(
                text(
                    "select entity_id from public.world_assertions "
                    "where scope_id = :scope"
                ),
                {"scope": scope},
            )
        )
    expected_v1 = sorted(
        resolve_sensitive_identity(
            scope_id=scope,
            namespace="official-id",
            normalized_value=raw,
            key_material=key_v1,
        ).canonical_key
        for raw in raw_ids
    )
    assert entity_ids == expected_v1
    for raw in raw_ids:
        assert all(raw not in entity_id for entity_id in entity_ids)
    loaded = keyed_store.load_assertions(scope)
    assert all(
        a.confidence.identity_match_confidence.value == 1.0 for a in loaded
    )

    # Idempotent replay of the plaintext batch inserts nothing new.
    replay = keyed_store.persist_ingestion(
        sources=(official,),
        assertions=assertions,
        scope_id=scope,
        now=now,
    )
    assert replay["assertions"] == 0

    # Rotation: partial re-hash denies retirement; complete proof,
    # with the expected set read from storage, allows it.
    rehash_map = {
        resolve_sensitive_identity(
            scope_id=scope,
            namespace="official-id",
            normalized_value=raw,
            key_material=key_v1,
        ).canonical_key: resolve_sensitive_identity(
            scope_id=scope,
            namespace="official-id",
            normalized_value=raw,
            key_material=key_v2,
        ).canonical_key
        for raw in raw_ids
    }
    partial = dict(list(rehash_map.items())[:1])
    with pytest.raises(IdentityDeniedError):
        keyed_store.verify_hmac_rotation(
            scope,
            old_key_version="v1",
            new_key_version="v2",
            rehash_map=partial,
        )
    proof = keyed_store.verify_hmac_rotation(
        scope,
        old_key_version="v1",
        new_key_version="v2",
        rehash_map=rehash_map,
    )
    assert proof.retire_old_key_allowed is True
    assert proof.expected_count == 2 and proof.missing_count == 0
