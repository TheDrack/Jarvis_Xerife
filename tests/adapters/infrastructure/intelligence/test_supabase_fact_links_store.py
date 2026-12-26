"""WM-FACT-LINKS-01 slice 3: fact-links persistence adapter (unit).

Fake PostgREST client records upserts; real PostgreSQL/PostgREST proof
lives in test_world_model_persist_e2e_postgres.py (CI ledger job).
"""

from __future__ import annotations

from datetime import datetime, timezone

from app.adapters.infrastructure.intelligence.supabase_fact_links_store import (
    FACT_LINKS_PERSISTENCE_ENV,
    SupabaseFactLinksStore,
    fact_links_persistence_enabled,
)
from app.application.services.news_fact_ingestion import NewsFactIngestor

NOW = datetime(2026, 12, 26, 15, 0, tzinfo=timezone.utc)


class _Response:
    def __init__(self, data):
        self.data = data


class _Query:
    def __init__(self, client, table):
        self._client = client
        self._table = table
        self._rows = None
        self._on_conflict = None
        self._ignore = False
        self._eq = None

    def upsert(self, rows, on_conflict=None, ignore_duplicates=False):
        self._rows = rows
        self._on_conflict = on_conflict
        self._ignore = ignore_duplicates
        return self

    def select(self, *_args):
        return self

    def eq(self, column, value):
        self._eq = (column, value)
        return self

    def execute(self):
        store = self._client.tables.setdefault(self._table, {})
        if self._rows is not None:
            inserted = []
            for row in self._rows:
                key = tuple(row[c] for c in self._on_conflict.split(","))
                if key in store and self._ignore:
                    continue
                store[key] = row
                inserted.append(row)
            return _Response(inserted)
        rows = list(store.values())
        if self._eq:
            column, value = self._eq
            rows = [r for r in rows if r.get(column) == value]
        return _Response(rows)


class FakeClient:
    def __init__(self):
        self.tables: dict[str, dict] = {}

    def table(self, name):
        return _Query(self, name)


def _ingested():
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
                        }
                    ],
                }
            ]
        },
        observed_at=NOW,
    )
    return ingestor, result


def test_flag_defaults_off_and_factory_returns_none() -> None:
    assert fact_links_persistence_enabled({}) is False
    assert fact_links_persistence_enabled({FACT_LINKS_PERSISTENCE_ENV: "true"})
    assert SupabaseFactLinksStore.from_env_if_enabled(FakeClient()) is None


def test_persist_ingestion_and_replay_inserts_nothing_new() -> None:
    ingestor, result = _ingested()
    store = SupabaseFactLinksStore(FakeClient())
    first = store.persist_ingestion(
        sources=ingestor.sources,
        assertions=result.assertions,
        scope_id=ingestor.scope_id,
        now=NOW,
    )
    assert first["assertions"] == 1
    # Quarantined news source sustains nothing: no change event.
    assert first["change_events"] == 0
    replay = store.persist_ingestion(
        sources=ingestor.sources,
        assertions=result.assertions,
        scope_id=ingestor.scope_id,
        now=NOW,
    )
    assert replay["assertions"] == 0
    assert replay["change_events"] == 0


def test_rebuild_from_stored_rows_reproduces_ids() -> None:
    ingestor, result = _ingested()
    store = SupabaseFactLinksStore(FakeClient())
    store.persist_ingestion(
        sources=ingestor.sources,
        assertions=result.assertions,
        scope_id=ingestor.scope_id,
        now=NOW,
    )
    loaded = store.load_assertions(ingestor.scope_id)
    assert [a.assertion_id for a in loaded] == [
        a.assertion_id for a in result.assertions
    ]
    sources = store.load_sources()
    assert sources and sources[0].quarantined is True
    assert sources[0].reliability.value == 0.20
    projection = store.rebuild_projection(ingestor.scope_id, now=NOW)
    assert projection.assertion_ids == (result.assertions[0].assertion_id,)
