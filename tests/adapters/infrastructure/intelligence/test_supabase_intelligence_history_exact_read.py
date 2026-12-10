"""Exact natural-key reads for the ADR-004 history adapter (C1)."""

from datetime import datetime, timedelta, timezone
from types import SimpleNamespace

import pytest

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
)


class FakeQuery:
    """Minimal PostgREST chain: upsert for writes, select/eq for reads."""

    def __init__(self, client, table_name):
        self.client = client
        self.table_name = table_name
        self.columns = None
        self.filters = []
        self.limit_value = None
        self.upsert_rows = None
        self.upsert_options = None

    def upsert(self, rows, **options):
        self.upsert_rows = rows
        self.upsert_options = options
        return self

    def select(self, columns):
        self.columns = columns
        return self

    def eq(self, column, value):
        self.filters.append((column, value))
        return self

    def limit(self, value):
        self.limit_value = value
        return self

    def execute(self):
        if self.upsert_rows is not None:
            self.client.calls.append(
                {
                    "table": self.table_name,
                    "rows": self.upsert_rows,
                    "options": self.upsert_options,
                }
            )
            return SimpleNamespace(error=self.client.response_error)
        self.client.reads.append(
            {
                "table": self.table_name,
                "columns": self.columns,
                "filters": list(self.filters),
                "limit": self.limit_value,
            }
        )
        rows = list(self.client.rows.get(self.table_name, []))
        matched = [row for row in rows if self._matches(row)]
        if self.limit_value is not None:
            matched = matched[: self.limit_value]
        return SimpleNamespace(data=matched, error=self.client.response_error)

    def _matches(self, row):
        for column, value in self.filters:
            stored = row.get(column)
            if column == "observed_at":
                if stored is None:
                    return False
                stored_dt = datetime.fromisoformat(str(stored).replace("Z", "+00:00"))
                value_dt = datetime.fromisoformat(str(value).replace("Z", "+00:00"))
                if stored_dt.astimezone(timezone.utc) != value_dt.astimezone(
                    timezone.utc
                ):
                    return False
            elif stored != value:
                return False
        return True


class FakeClient:
    def __init__(self, *, response_error=None):
        self.calls = []
        self.reads = []
        self.rows = {}
        self.response_error = response_error

    def table(self, table_name):
        return FakeQuery(self, table_name)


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


def _reference(observation):
    return SourceObservationReference.from_observation(observation)


def test_get_observation_returns_the_exact_stored_observation():
    now = datetime(2026, 11, 3, 10, 0, tzinfo=timezone.utc)
    stored = _observation(observed_at=now, collected_at=now)
    client = FakeClient()
    client.rows = {
        OBSERVATION_TABLE: [
            SupabaseIntelligenceHistoryAdapter._observation_row(stored)
        ]
    }
    adapter = SupabaseIntelligenceHistoryAdapter(client)

    found = adapter.get_observation(_reference(stored))

    assert found == stored
    read = client.reads[0]
    assert read["table"] == OBSERVATION_TABLE
    assert {column for column, _ in read["filters"]} == {
        "source_id",
        "entity_type",
        "entity_id",
        "observed_at",
        "content_hash",
    }


def test_get_observation_returns_none_when_no_row_matches():
    now = datetime(2026, 11, 3, 10, 0, tzinfo=timezone.utc)
    stored = _observation(observed_at=now, collected_at=now)
    adapter = SupabaseIntelligenceHistoryAdapter(FakeClient())

    assert adapter.get_observation(_reference(stored)) is None


def test_get_observation_matches_observed_at_by_instant_across_offsets():
    observed = datetime(2026, 11, 3, 11, 0, tzinfo=timezone(timedelta(hours=1)))
    stored = _observation(observed_at=observed, collected_at=observed)
    client = FakeClient()
    client.rows = {
        OBSERVATION_TABLE: [
            SupabaseIntelligenceHistoryAdapter._observation_row(stored)
        ]
    }
    adapter = SupabaseIntelligenceHistoryAdapter(client)
    reference = _reference(stored)

    assert reference.observed_at == datetime(2026, 11, 3, 10, 0, tzinfo=timezone.utc)
    assert adapter.get_observation(reference) == stored


def test_get_observation_rejects_incompatible_stored_payload():
    now = datetime(2026, 11, 3, 10, 0, tzinfo=timezone.utc)
    stored = _observation(observed_at=now, collected_at=now)
    tampered_payload = _observation(
        observed_at=now, collected_at=now, speed=19.0
    ).model_dump(mode="json")
    row = SupabaseIntelligenceHistoryAdapter._observation_row(stored)
    row["payload"] = tampered_payload
    client = FakeClient()
    client.rows = {OBSERVATION_TABLE: [row]}
    adapter = SupabaseIntelligenceHistoryAdapter(client)

    with pytest.raises(
        IntelligenceHistoryPersistenceError, match="incompatible with the reference"
    ):
        adapter.get_observation(_reference(stored))


def test_get_observation_rejects_multiple_rows_for_a_unique_reference():
    now = datetime(2026, 11, 3, 10, 0, tzinfo=timezone.utc)
    stored = _observation(observed_at=now, collected_at=now)
    row = SupabaseIntelligenceHistoryAdapter._observation_row(stored)
    client = FakeClient()
    client.rows = {OBSERVATION_TABLE: [row, dict(row)]}
    adapter = SupabaseIntelligenceHistoryAdapter(client)

    with pytest.raises(
        IntelligenceHistoryPersistenceError, match="multiple rows"
    ):
        adapter.get_observation(_reference(stored))


def test_get_observation_rejects_non_reference_argument():
    adapter = SupabaseIntelligenceHistoryAdapter(FakeClient())

    with pytest.raises(TypeError, match="SourceObservationReference"):
        adapter.get_observation({"source_id": "gods_eye_view"})


def test_get_observation_surfaces_lookup_errors_without_leaking():
    now = datetime(2026, 11, 3, 10, 0, tzinfo=timezone.utc)
    stored = _observation(observed_at=now, collected_at=now)
    client = FakeClient(response_error={"message": "database unavailable"})
    adapter = SupabaseIntelligenceHistoryAdapter(client)

    with pytest.raises(
        IntelligenceHistoryPersistenceError, match="lookup returned an error"
    ):
        adapter.get_observation(_reference(stored))


def test_replaying_the_same_report_writes_identical_rows():
    """Replay is safe: the same observation re-persists with the same
    natural key and content_hash, so the DB unique constraint dedupes it."""
    now = datetime(2026, 11, 3, 10, 0, tzinfo=timezone.utc)
    client = FakeClient()
    adapter = SupabaseIntelligenceHistoryAdapter(client)
    report = IntelligenceReport(
        observations=(_observation(observed_at=now, collected_at=now),),
        input_event_count=0,
        unique_event_count=0,
        duplicate_event_count=0,
        input_observation_count=1,
        unique_observation_count=1,
    )

    adapter.persist(report)
    adapter.persist(report)

    rows = [call["rows"][0] for call in client.calls]
    assert len(rows) == 2
    assert rows[0] == rows[1]
    assert rows[0]["content_hash"] == _reference(
        _observation(observed_at=now, collected_at=now)
    ).content_hash
