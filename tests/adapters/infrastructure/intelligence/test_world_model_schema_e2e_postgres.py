"""Real PostgreSQL proof of the World Model persistence schema (C1, ADR-007).

The migration supabase/migrations/20261212160000_world_model_persistence.sql
is the schema gate for the future WorldModelRepository.persist() adapter:
this module proves, against a real disposable PostgreSQL with the ADR-004
and World Model migrations applied, that the constraints actually enforce
the domain semantics -- scoped claim uniqueness, evidence FK, projection
version dedup, scope integrity, CAS pointer and append-only grants.

Runs in the ledger-postgres-e2e CI job, which applies both migrations.
Without JARVIS_TASK_QUEUE_E2E_POSTGRES_URL every test skips: the full
pytest suite has no PostgreSQL and must not fail because of that.
"""

from __future__ import annotations

import os
from datetime import datetime, timezone

import pytest
from sqlalchemy import create_engine, text
from sqlalchemy.exc import IntegrityError, ProgrammingError

PG_URL_ENV = "JARVIS_TASK_QUEUE_E2E_POSTGRES_URL"

pytestmark = pytest.mark.skipif(
    not os.getenv(PG_URL_ENV),
    reason=f"{PG_URL_ENV} not set; disposable PostgreSQL unavailable",
)

OBSERVED_AT = datetime(2026, 12, 12, 12, 0, tzinfo=timezone.utc)
CONTENT_HASH = "a" * 64
OTHER_HASH = "b" * 64
CLAIM_KEY = "c" * 64
PROJECTION_KEY = "d" * 64
PROJECTION_KEY_V2 = "e" * 64
ENTITY_ID = "entity:" + "f" * 64
IDENTITY_ID = "identity:" + "0" * 64


def _normalize_pg_url(url: str) -> str:
    if url.startswith("postgres://"):
        return "postgresql+psycopg2://" + url[len("postgres://"):]
    if url.startswith("postgresql://"):
        return "postgresql+psycopg2://" + url[len("postgresql://"):]
    return url


@pytest.fixture()
def engine():
    eng = create_engine(_normalize_pg_url(os.environ[PG_URL_ENV]))
    with eng.begin() as conn:
        conn.execute(
            text(
                "TRUNCATE public.world_model_active_projections, "
                "public.world_model_projections, "
                "public.world_model_snapshots, "
                "public.intelligence_observation_snapshots CASCADE"
            )
        )
    yield eng
    eng.dispose()


def _insert_evidence(conn, content_hash=CONTENT_HASH):
    conn.execute(
        text(
            "INSERT INTO public.intelligence_observation_snapshots "
            "(source_id, observation_id, entity_type, entity_id, observed_at, "
            " content_hash, payload) VALUES "
            "('src-1', 'obs-1', 'device', 'dev-1', :observed_at, :hash, '{}')"
        ),
        {"observed_at": OBSERVED_AT, "hash": content_hash},
    )


def _insert_snapshot(
    conn,
    record_id="snap-1",
    scope_class="tenant",
    scope_id="tenant-1",
    idempotency_key=CLAIM_KEY,
    content_hash=CONTENT_HASH,
):
    conn.execute(
        text(
            "INSERT INTO public.world_model_snapshots "
            "(record_id, scope_class, scope_id, idempotency_key, content_hash, "
            " source_id, entity_type, provider_entity_id, observed_at, "
            " scope_decision, recorded_at) VALUES "
            "(:record_id, :scope_class, :scope_id, :key, :hash, "
            " 'src-1', 'device', 'dev-1', :observed_at, '{}', :observed_at)"
        ),
        {
            "record_id": record_id,
            "scope_class": scope_class,
            "scope_id": scope_id,
            "key": idempotency_key,
            "hash": content_hash,
            "observed_at": OBSERVED_AT,
        },
    )


def _insert_projection(
    conn,
    record_id="proj-1",
    snapshot_record_id="snap-1",
    scope_class="tenant",
    scope_id="tenant-1",
    projection_key=PROJECTION_KEY,
    projector_version="1",
):
    conn.execute(
        text(
            "INSERT INTO public.world_model_projections "
            "(record_id, snapshot_record_id, scope_class, scope_id, entity_id, "
            " identity_id, identity_namespace, identity_key_digest, identity_kind, "
            " identity_method, identity_version, source_id, entity_type, "
            " provider_entity_id, observed_at, snapshot_content_hash, "
            " projector_id, projector_version, projection_idempotency_key, "
            " scope_decision, recorded_at) VALUES "
            "(:record_id, :snapshot_record_id, :scope_class, :scope_id, :entity_id, "
            " :identity_id, 'provider:ns', :digest, 'provider', "
            " 'provider-entity-id', '1', 'src-1', 'device', "
            " 'dev-1', :observed_at, :hash, "
            " 'projector-1', :projector_version, :projection_key, "
            " '{}', :observed_at)"
        ),
        {
            "record_id": record_id,
            "snapshot_record_id": snapshot_record_id,
            "scope_class": scope_class,
            "scope_id": scope_id,
            "entity_id": ENTITY_ID,
            "identity_id": IDENTITY_ID,
            "digest": "1" * 64,
            "observed_at": OBSERVED_AT,
            "hash": CONTENT_HASH,
            "projector_version": projector_version,
            "projection_key": projection_key,
        },
    )


def test_claim_requires_existing_evidence_row(engine):
    """A scoped claim cannot exist without the ADR-004 evidence row."""
    with engine.begin() as conn:
        with pytest.raises(IntegrityError):
            _insert_snapshot(conn)
    with engine.begin() as conn:
        _insert_evidence(conn)
        _insert_snapshot(conn)


def test_claim_unique_is_scoped(engine):
    """Same claim key collides inside one scope, never across scopes."""
    with engine.begin() as conn:
        _insert_evidence(conn)
        _insert_snapshot(conn)
        # Same scope_id, different scope_class: a different scope entirely.
        _insert_snapshot(conn, record_id="snap-2", scope_class="user")
    with engine.begin() as conn:
        with pytest.raises(IntegrityError):
            _insert_snapshot(conn, record_id="snap-3")


def test_projection_version_dedup_is_scoped(engine):
    """Replay of one projector version dedups; a new version inserts."""
    with engine.begin() as conn:
        _insert_evidence(conn)
        _insert_snapshot(conn)
        _insert_projection(conn)
        _insert_projection(
            conn,
            record_id="proj-2",
            projection_key=PROJECTION_KEY_V2,
            projector_version="2",
        )
    with engine.begin() as conn:
        with pytest.raises(IntegrityError):
            _insert_projection(conn, record_id="proj-3")


def test_projection_scope_must_match_snapshot_scope(engine):
    """Composite FK pins a projection to its snapshot's exact scope."""
    with engine.begin() as conn:
        _insert_evidence(conn)
        _insert_snapshot(conn)
    with engine.begin() as conn:
        with pytest.raises(IntegrityError):
            _insert_projection(conn, scope_id="tenant-2")


def test_active_pointer_cas_and_same_snapshot_fk(engine):
    """Pointer targets only versions of its snapshot; CAS is one UPDATE."""
    with engine.begin() as conn:
        _insert_evidence(conn)
        _insert_snapshot(conn)
        _insert_snapshot(conn, record_id="snap-2", idempotency_key="9" * 64)
        _insert_projection(conn)
        _insert_projection(
            conn,
            record_id="proj-2",
            projection_key=PROJECTION_KEY_V2,
            projector_version="2",
        )
        conn.execute(
            text(
                "INSERT INTO public.world_model_active_projections "
                "(snapshot_record_id, projection_record_id, projector_version) "
                "VALUES ('snap-1', 'proj-1', '1')"
            )
        )
        # CAS with the wrong expected version moves nothing.
        result = conn.execute(
            text(
                "UPDATE public.world_model_active_projections "
                "SET projection_record_id = 'proj-2', projector_version = '2' "
                "WHERE snapshot_record_id = 'snap-1' AND projector_version = '9'"
            )
        )
        assert result.rowcount == 0
        # CAS with the expected version promotes exactly once.
        result = conn.execute(
            text(
                "UPDATE public.world_model_active_projections "
                "SET projection_record_id = 'proj-2', projector_version = '2' "
                "WHERE snapshot_record_id = 'snap-1' AND projector_version = '1'"
            )
        )
        assert result.rowcount == 1
    # Pointer for snap-2 cannot target a version of snap-1.
    with engine.begin() as conn:
        with pytest.raises(IntegrityError):
            conn.execute(
                text(
                    "INSERT INTO public.world_model_active_projections "
                    "(snapshot_record_id, projection_record_id, projector_version) "
                    "VALUES ('snap-2', 'proj-1', '1')"
                )
            )


def test_active_pointer_version_must_match_projection_row(engine):
    """Declared projector_version is bound to the referenced row (PR #928 review).

    Without the three-column FK, a pointer could reference proj-1 (real
    version '1') while declaring projector_version='9', and the CAS would
    compare inconsistent metadata.
    """
    with engine.begin() as conn:
        _insert_evidence(conn)
        _insert_snapshot(conn)
        _insert_projection(conn)  # proj-1, projector_version '1'
    # Insert with a divergent declared version is refused.
    with engine.begin() as conn:
        with pytest.raises(IntegrityError):
            conn.execute(
                text(
                    "INSERT INTO public.world_model_active_projections "
                    "(snapshot_record_id, projection_record_id, projector_version) "
                    "VALUES ('snap-1', 'proj-1', '9')"
                )
            )
    with engine.begin() as conn:
        conn.execute(
            text(
                "INSERT INTO public.world_model_active_projections "
                "(snapshot_record_id, projection_record_id, projector_version) "
                "VALUES ('snap-1', 'proj-1', '1')"
            )
        )
    # Updating only the declared version, without moving to a row that
    # really has that version, is refused too.
    with engine.begin() as conn:
        with pytest.raises(IntegrityError):
            conn.execute(
                text(
                    "UPDATE public.world_model_active_projections "
                    "SET projector_version = '9' "
                    "WHERE snapshot_record_id = 'snap-1'"
                )
            )


def test_append_only_grants_for_service_role(engine):
    """service_role can append and CAS, never rewrite or delete evidence."""
    with engine.begin() as conn:
        _insert_evidence(conn)
        _insert_snapshot(conn)
        _insert_projection(conn)
        conn.execute(
            text(
                "INSERT INTO public.world_model_active_projections "
                "(snapshot_record_id, projection_record_id, projector_version) "
                "VALUES ('snap-1', 'proj-1', '1')"
            )
        )
    denied = [
        "UPDATE public.world_model_snapshots SET scope_id = 'x'",
        "DELETE FROM public.world_model_snapshots",
        "UPDATE public.world_model_projections SET scope_id = 'x'",
        "DELETE FROM public.world_model_projections",
        "DELETE FROM public.world_model_active_projections",
    ]
    for statement in denied:
        with engine.begin() as conn:
            conn.execute(text("SET ROLE service_role"))
            with pytest.raises(ProgrammingError):
                conn.execute(text(statement))
    with engine.begin() as conn:
        conn.execute(text("SET ROLE service_role"))
        result = conn.execute(
            text(
                "UPDATE public.world_model_active_projections "
                "SET projector_version = '1' WHERE snapshot_record_id = 'snap-1'"
            )
        )
        assert result.rowcount == 1


def test_domain_check_constraints(engine):
    """Hash/scope/entity formats mirror the domain contract."""
    with engine.begin() as conn:
        _insert_evidence(conn)
    bad_snapshots = [
        {"idempotency_key": "not-a-hash"},
        {"scope_class": "planet"},
        {"content_hash": OTHER_HASH},  # no evidence row for this hash
    ]
    for overrides in bad_snapshots:
        with engine.begin() as conn:
            with pytest.raises(IntegrityError):
                _insert_snapshot(conn, **overrides)
