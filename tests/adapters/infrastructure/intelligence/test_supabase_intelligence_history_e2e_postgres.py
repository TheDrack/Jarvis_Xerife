"""Real PostgreSQL/PostgREST integration for get_observation (C1, ADR-004).

The fake-based tests in
test_supabase_intelligence_history_exact_read.py prove the adapter's query
shape and error handling against a FakeClient. This module proves the same
behaviour against a real disposable PostgreSQL 16 database with the ADR-004
migration applied and a real PostgREST server in front of it, using the
project's real supabase-py client -- the exact path production uses.
persist() writes through PostgREST; get_observation() reads through
PostgREST. No in-memory fake is involved.

How to run locally
------------------
1. Install PostgreSQL 16 (Debian/Ubuntu)::

       sudo apt-get install -y postgresql-16
       sudo pg_ctlcluster 16 main start   # if the cluster is not online

2. Create the test database and roles (same setup as
   tests/multiagent/test_http_e2e_postgres.py)::

       sudo -u postgres psql -v ON_ERROR_STOP=1 <<'SQL'
       CREATE ROLE anon NOLOGIN;
       CREATE ROLE authenticated NOLOGIN;
       -- BYPASSRLS mirrors Supabase: the production service_role bypasses
       -- RLS by design, so the grants on the intelligence tables govern it.
       CREATE ROLE service_role NOLOGIN BYPASSRLS;
       CREATE ROLE jarvis_test LOGIN PASSWORD 'jarvis_test_local' IN ROLE service_role;
       CREATE DATABASE jarvis_test OWNER jarvis_test;
       SQL

   The password above is a throwaway credential for the LOCAL test
   database only. Never reuse a production password here.

3. Apply the ADR-004 migration, as jarvis_test::

       export PGPASSWORD=jarvis_test_local
       psql -h 127.0.0.1 -U jarvis_test -d jarvis_test -v ON_ERROR_STOP=1 -q \
         -f supabase/migrations/20261103184307_20261103100304_intelligence_history.sql

4. Run PostgREST v12 against the disposable database (same config as the
   ledger-postgres-e2e CI job)::

       PGRST_DB_URI='postgres://jarvis_test:jarvis_test_local@127.0.0.1:5432/jarvis_test' \
       PGRST_DB_SCHEMAS=public \
       PGRST_DB_ANON_ROLE=anon \
       PGRST_JWT_SECRET=jarvis_test_postgrest_jwt_secret \
       postgrest

   The JWT secret above is a throwaway credential for the LOCAL test
   PostgREST only. Never reuse a production secret here.

5. Run this module with the venv::

       JARVIS_TASK_QUEUE_E2E_POSTGRES_URL='postgresql+psycopg2://jarvis_test:jarvis_test_local@127.0.0.1:5432/jarvis_test' \
       JARVIS_INTELLIGENCE_E2E_POSTGREST_URL='http://127.0.0.1:3000' \
       JARVIS_INTELLIGENCE_E2E_POSTGREST_JWT_SECRET='jarvis_test_postgrest_jwt_secret' \
         /home/hatch/.venvs/jx-full/bin/python -m pytest \
         tests/adapters/infrastructure/intelligence/test_supabase_intelligence_history_e2e_postgres.py -q -p no:cacheprovider --no-cov

   Without these three variables every test in this module skips: CI has
   no Postgres/PostgREST and must not fail because of that. The URLs and
   the secret are read from the environment (never hard-coded).

The observation table is truncated before and after each test so tests
never see each other's rows. The event table is untouched.
"""

from __future__ import annotations

import json
import os
from datetime import datetime, timedelta, timezone

import pytest
from sqlalchemy import create_engine, text
from sqlalchemy.exc import IntegrityError

from app.adapters.infrastructure.intelligence.supabase_intelligence_history import (
    OBSERVATION_TABLE,
    IntelligenceHistoryPersistenceError,
    SupabaseIntelligenceHistoryAdapter,
)
from app.domain.intelligence.contracts import (
    IntelligenceEvidence,
    IntelligenceObservation,
    IntelligenceReport,
    SourceObservationReference,
    semantic_observation_hash,
)

PG_URL_ENV = "JARVIS_TASK_QUEUE_E2E_POSTGRES_URL"
POSTGREST_URL_ENV = "JARVIS_INTELLIGENCE_E2E_POSTGREST_URL"
POSTGREST_JWT_SECRET_ENV = "JARVIS_INTELLIGENCE_E2E_POSTGREST_JWT_SECRET"

MIGRATION_FILE = (
    "supabase/migrations/"
    "20261103184307_20261103100304_intelligence_history.sql"
)

SERVICE_ROLE = "service_role"

# The ADR-004 natural key, in migration order. The real unique constraint
# must cover exactly these columns (see test_e2e_unique_constraint_is_real).
NATURAL_KEY_COLUMNS = (
    "source_id",
    "entity_type",
    "entity_id",
    "observed_at",
    "content_hash",
)


def _normalize_pg_url(url: str) -> str:
    """Force the psycopg2 driver: SQLAlchemy's bare postgresql:// picks psycopg 3."""
    if url.startswith("postgres://"):
        return "postgresql+psycopg2://" + url[len("postgres://"):]
    if url.startswith("postgresql://"):
        return "postgresql+psycopg2://" + url[len("postgresql://"):]
    return url


def _service_role_jwt(secret: str) -> str:
    """Mint a short-lived service_role JWT for the disposable PostgREST.

    PostgREST validates the Bearer token against PGRST_JWT_SECRET and
    takes the effective role from the ``role`` claim. The secret is a
    throwaway test credential, read from the environment, never hard-coded.
    """
    import jwt

    now = datetime.now(timezone.utc)
    return jwt.encode(
        {"role": SERVICE_ROLE, "iat": now, "exp": now + timedelta(hours=1)},
        secret,
        algorithm="HS256",
    )


def _real_supabase_client(postgrest_url: str, service_jwt: str):
    """Build the project's real supabase-py client against bare PostgREST.

    supabase-py assumes the Supabase gateway layout and serves PostgREST
    under ``/rest/v1``; a bare PostgREST server serves tables at the root.
    The client itself is real -- only its internal PostgREST endpoint is
    re-pointed at the bare root, so ``client.table()`` still speaks real
    HTTP to the real PostgREST server.
    """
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
    # CASCADE: world_model_snapshots references this table by natural key
    # (C1 schema), so a plain TRUNCATE is refused. Test cleanup only; the
    # cascade also clears the World Model claim tables between tests.
    with engine.begin() as conn:
        conn.execute(text(f"TRUNCATE public.{OBSERVATION_TABLE} CASCADE"))


def _count_observations(engine) -> int:
    with engine.connect() as conn:
        return conn.execute(
            text(f"select count(*) from public.{OBSERVATION_TABLE}")
        ).scalar_one()


def _db_observation(engine, reference: SourceObservationReference) -> dict | None:
    with engine.connect() as conn:
        row = conn.execute(
            text(
                f"select * from public.{OBSERVATION_TABLE} "
                "where source_id = :source_id "
                "and entity_type = :entity_type "
                "and entity_id = :entity_id "
                "and observed_at = cast(:observed_at as timestamptz) "
                "and content_hash = :content_hash"
            ),
            {
                "source_id": reference.source_id,
                "entity_type": reference.entity_type,
                "entity_id": reference.entity_id,
                "observed_at": reference.observed_at.isoformat(),
                "content_hash": reference.content_hash,
            },
        ).mappings().first()
    return dict(row) if row else None


@pytest.fixture()
def pg_e2e():
    pg_url = os.environ.get(PG_URL_ENV, "").strip()
    postgrest_url = os.environ.get(POSTGREST_URL_ENV, "").strip()
    jwt_secret = os.environ.get(POSTGREST_JWT_SECRET_ENV, "").strip()
    if not pg_url or not postgrest_url or not jwt_secret:
        pytest.skip(
            f"{PG_URL_ENV}, {POSTGREST_URL_ENV} and "
            f"{POSTGREST_JWT_SECRET_ENV} must all be set; this module needs "
            "a disposable PostgreSQL with the ADR-004 migration applied and "
            "a disposable PostgREST in front of it (see the module "
            "docstring). CI jobs without the dedicated disposable "
            "PostgreSQL/PostgREST services skip these tests."
        )
    try:
        from supabase import create_client  # noqa: F401  (import check)
    except ImportError:
        # The environment variables are set, so this module is meant to
        # run here: a missing client is a real failure, not a skip. The
        # ledger-postgres-e2e CI job installs supabase-py for this module.
        pytest.fail(
            "supabase-py is not installed; the ledger-postgres-e2e CI job "
            "installs it for this module."
        )
    try:
        import jwt  # noqa: F401  (import check)
    except ImportError:
        pytest.fail(
            "PyJWT is not installed; it mints the disposable service_role "
            "token for the PostgREST in this module."
        )
    engine = create_engine(_normalize_pg_url(pg_url), pool_pre_ping=True)
    try:
        with engine.connect() as conn:
            conn.execute(text("select 1")).scalar_one()
            table_exists = (
                conn.execute(
                    text(
                        "select count(*) from information_schema.tables "
                        "where table_schema = 'public' "
                        f"and table_name = '{OBSERVATION_TABLE}'"
                    )
                ).scalar_one()
                > 0
            )
    except Exception as exc:
        engine.dispose()
        pytest.fail(f"Postgres E2E database at {PG_URL_ENV} is not usable: {exc!r}")
    if not table_exists:
        engine.dispose()
        pytest.fail(
            "Postgres E2E database is missing the "
            f"{OBSERVATION_TABLE} table (apply {MIGRATION_FILE} first)"
        )
    _truncate(engine)
    client = _real_supabase_client(postgrest_url, _service_role_jwt(jwt_secret))
    adapter = SupabaseIntelligenceHistoryAdapter(client)
    yield engine, adapter
    _truncate(engine)
    engine.dispose()


def _observation(*, observed_at, collected_at, speed=12.5):
    return IntelligenceObservation(
        observation_id="aircraft:abc123",
        source_id="gods_eye_view",
        entity_type="aircraft",
        entity_id="abc123",
        observed_at=observed_at,
        attributes={"speed_mps": speed, "callsign": "TEST123"},
        evidence=(
            IntelligenceEvidence(
                source_id="gods_eye_view",
                source_name="God's Eye View",
                url="https://example.org/aircraft",
                publisher="GEV",
                collected_at=collected_at,
                license_or_terms="Upstream dataset terms apply",
            ),
        ),
    )


def _report(observation):
    return IntelligenceReport(
        observations=(observation,),
        input_event_count=0,
        unique_event_count=0,
        duplicate_event_count=0,
        input_observation_count=1,
        unique_observation_count=1,
    )


def _reference(observation):
    return SourceObservationReference.from_observation(observation)


def test_e2e_persist_and_get_observation_round_trip(pg_e2e):
    """persist() through real PostgREST, get_observation() reads it back."""
    engine, adapter = pg_e2e
    now = datetime(2026, 11, 3, 10, 0, tzinfo=timezone.utc)
    stored = _observation(observed_at=now, collected_at=now)
    reference = _reference(stored)

    adapter.persist(_report(stored))

    row = _db_observation(engine, reference)
    assert row is not None
    assert row["content_hash"] == reference.content_hash
    assert _count_observations(engine) == 1

    found = adapter.get_observation(reference)
    assert found == stored
    assert found.observation_id == "aircraft:abc123"
    assert semantic_observation_hash(found) == reference.content_hash


def test_e2e_observed_at_matches_by_instant_across_offsets(pg_e2e):
    """A +01:00 observed_at is the same instant as the UTC reference.

    The adapter sends the reference observed_at as UTC ISO; PostgreSQL
    compares timestamptz by instant, so the row written with a +01:00
    offset must match.
    """
    _, adapter = pg_e2e
    observed = datetime(2026, 11, 3, 11, 0, tzinfo=timezone(timedelta(hours=1)))
    stored = _observation(observed_at=observed, collected_at=observed)
    reference = _reference(stored)

    assert reference.observed_at == datetime(2026, 11, 3, 10, 0, tzinfo=timezone.utc)

    adapter.persist(_report(stored))

    assert adapter.get_observation(reference) == stored


def test_e2e_collected_at_varies_without_changing_content_hash(pg_e2e):
    """Two observations differing only in collected_at share one row.

    collected_at is volatile evidence: it must not change the semantic
    hash, so the second persist is a duplicate of the first and the real
    unique constraint keeps exactly one row.
    """
    engine, adapter = pg_e2e
    now = datetime(2026, 11, 3, 10, 0, tzinfo=timezone.utc)
    first = _observation(observed_at=now, collected_at=now)
    second = _observation(
        observed_at=now,
        collected_at=now + timedelta(hours=2),
    )
    reference = _reference(first)

    assert semantic_observation_hash(first) == semantic_observation_hash(second)
    assert _reference(second) == reference

    adapter.persist(_report(first))
    adapter.persist(_report(second))

    assert _count_observations(engine) == 1
    row = _db_observation(engine, reference)
    assert row is not None
    # The first persist won: the stored payload keeps the first
    # collected_at. Compare by instant, not by string: pydantic serializes
    # UTC datetimes with a "Z" suffix, while datetime.isoformat() uses
    # "+00:00" for the same instant.
    stored_collected_at = datetime.fromisoformat(
        row["payload"]["evidence"][0]["collected_at"].replace("Z", "+00:00")
    )
    assert stored_collected_at == now
    assert adapter.get_observation(reference) == first


def test_e2e_same_entity_different_observed_at_is_distinct(pg_e2e):
    """observed_at is part of the identity: another time is another row."""
    engine, adapter = pg_e2e
    first_at = datetime(2026, 11, 3, 10, 0, tzinfo=timezone.utc)
    second_at = datetime(2026, 11, 3, 11, 0, tzinfo=timezone.utc)
    first = _observation(observed_at=first_at, collected_at=first_at)
    second = _observation(observed_at=second_at, collected_at=second_at)

    assert _reference(first).content_hash != _reference(second).content_hash

    adapter.persist(_report(first))
    adapter.persist(_report(second))

    assert _count_observations(engine) == 2
    assert adapter.get_observation(_reference(first)) == first
    assert adapter.get_observation(_reference(second)) == second


def test_e2e_get_observation_returns_none_when_absent(pg_e2e):
    _, adapter = pg_e2e
    now = datetime(2026, 11, 3, 10, 0, tzinfo=timezone.utc)
    stored = _observation(observed_at=now, collected_at=now)

    assert adapter.get_observation(_reference(stored)) is None


def test_e2e_lookup_error_is_sanitized(pg_e2e):
    """A real transport failure surfaces only as the sanitized error.

    The adapter points at an unreachable PostgREST endpoint, so the
    underlying httpx error is real; get_observation() must still raise
    only IntelligenceHistoryPersistenceError('observation lookup failed'),
    without leaking the endpoint, the token or the transport detail.
    """
    pg_url = os.environ.get(PG_URL_ENV, "").strip()
    jwt_secret = os.environ.get(POSTGREST_JWT_SECRET_ENV, "").strip()
    assert pg_url and jwt_secret
    unreachable = _real_supabase_client(
        "http://127.0.0.1:9", _service_role_jwt(jwt_secret)
    )
    adapter = SupabaseIntelligenceHistoryAdapter(unreachable)
    now = datetime(2026, 11, 3, 10, 0, tzinfo=timezone.utc)
    stored = _observation(observed_at=now, collected_at=now)

    with pytest.raises(
        IntelligenceHistoryPersistenceError, match="observation lookup failed"
    ):
        adapter.get_observation(_reference(stored))


def test_e2e_unique_constraint_is_real(pg_e2e):
    """The disposable database itself enforces the ADR-004 natural key.

    The fake-based tests can only simulate a duplicate row. Here the
    constraint is confirmed in pg_constraint and a direct duplicate
    INSERT is rejected by PostgreSQL with a unique violation (23505),
    so the adapter's ignore-duplicates upsert rests on a real guarantee.
    """
    engine, adapter = pg_e2e
    now = datetime(2026, 11, 3, 10, 0, tzinfo=timezone.utc)
    stored = _observation(observed_at=now, collected_at=now)
    reference = _reference(stored)

    with engine.connect() as conn:
        definition = conn.execute(
            text(
                "select pg_get_constraintdef(oid) as definition "
                "from pg_constraint "
                "where conrelid = "
                f"'public.{OBSERVATION_TABLE}'::regclass "
                "and contype = 'u'"
            )
        ).mappings().first()
    assert definition is not None
    assert definition["definition"] == (
        f"UNIQUE ({', '.join(NATURAL_KEY_COLUMNS)})"
    )

    # One row through the real PostgREST path first.
    adapter.persist(_report(stored))
    assert _count_observations(engine) == 1

    # The same natural key inserted directly must be rejected.
    row = SupabaseIntelligenceHistoryAdapter._observation_row(stored)
    with pytest.raises(IntegrityError) as excinfo:
        with engine.begin() as conn:
            conn.execute(
                text(
                    f"insert into public.{OBSERVATION_TABLE} "
                    "(source_id, observation_id, entity_type, entity_id, "
                    "observed_at, content_hash, payload) values "
                    "(:source_id, :observation_id, :entity_type, :entity_id, "
                    ":observed_at, :content_hash, "
                    "cast(:payload as jsonb))"
                ),
                {**row, "payload": json.dumps(row["payload"])},
            )
    assert excinfo.value.orig.pgcode == "23505"

    # The adapter's replay still leaves exactly one row.
    adapter.persist(_report(stored))
    assert _count_observations(engine) == 1
    assert adapter.get_observation(reference) == stored
