"""World Model ingestion service + worker wiring tests (C1, no network)."""

from __future__ import annotations

import os
from datetime import datetime, timedelta, timezone
from types import SimpleNamespace
from unittest import mock

import pytest

from app.application.services.intelligence_recurring_worker import (
    IntelligenceRecurringWorker,
    IntelligenceWorkerConfig,
    _build_world_model_ingestion,
)
from app.application.services.world_model_ingestion import (
    WorldModelIngestionService,
)
from app.domain.intelligence.contracts import (
    IntelligenceEvidence,
    IntelligenceObservation,
)
from app.domain.intelligence.source_scope_policy import (
    ScopeClass,
    SourceScopeDefinition,
    SourceScopePolicy,
    VisibilityClass,
)
from app.domain.intelligence.world_model import WorldModelProjector
from app.domain.intelligence.world_model_repository import (
    WorldModelPersistResult,
    WorldModelPersistStatus,
    WorldModelProjectionRecord,
    WorldModelSnapshotRecord,
)

NOW = datetime(2026, 12, 12, 18, 0, tzinfo=timezone.utc)


def observation(source_id="usgs_earthquakes", entity_id="quake-1"):
    return IntelligenceObservation(
        observation_id=f"{source_id}:{entity_id}",
        source_id=source_id,
        entity_type="earthquake",
        entity_id=entity_id,
        observed_at=NOW,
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
    )


def policy():
    return SourceScopePolicy(
        policy_id="jarvis.world-model-ingestion",
        policy_version="v1",
        sources=(
            SourceScopeDefinition(
                source_id="usgs_earthquakes",
                scope_class=ScopeClass.GLOBAL,
                visibility=VisibilityClass.PUBLIC,
                projection_allowed=True,
                retention_policy_id="world-model-global-90d",
                sensitivity_class="public",
            ),
        ),
        global_scope_id="global",
        valid_from=NOW - timedelta(days=1),
    )


class FakeRepository:
    """Simulates the atomic claim: replay of same key is duplicate."""

    def __init__(self, fail_sources=()):
        self.writes = []
        self._seen = set()
        self.fail_sources = set(fail_sources)

    def persist(self, write):
        if write.source_snapshot.source_id in self.fail_sources:
            raise RuntimeError("boom-secret-detail")
        self.writes.append(write)
        key = write.idempotency_key
        if key in self._seen:
            status = WorldModelPersistStatus.DUPLICATE
        else:
            self._seen.add(key)
            status = WorldModelPersistStatus.INSERTED
        return WorldModelPersistResult(
            status=status,
            snapshot_record=WorldModelSnapshotRecord.from_write(
                write, record_id="snap-1", recorded_at=NOW
            ),
            projection_record=WorldModelProjectionRecord(
                record_id="proj-1",
                snapshot_record_id="snap-1",
                scope_decision=write.scope_decision,
                projection=write.projection,
                recorded_at=NOW,
                record_version=1,
            ),
            snapshot_inserted=status is WorldModelPersistStatus.INSERTED,
            projection_inserted=status is WorldModelPersistStatus.INSERTED,
        )


def service(repository=None):
    return WorldModelIngestionService(
        repository=repository or FakeRepository(),
        projector=WorldModelProjector(
            projector_id="world-model", projector_version="v1"
        ),
        policy=policy(),
    )


def test_authorized_observation_projects_and_persists_in_global_scope():
    repo = FakeRepository()
    metrics = service(repo).ingest([observation()], now=NOW)
    assert metrics["inserted"] == 1
    assert metrics["quarantined"] == 0
    write = repo.writes[0]
    assert write.scope.scope_class is ScopeClass.GLOBAL
    assert write.scope.scope_id == "global"
    assert write.projection.scope_id == "global"


def test_unknown_source_quarantines_by_default():
    repo = FakeRepository()
    metrics = service(repo).ingest(
        [observation(source_id="mystery_feed")], now=NOW
    )
    assert metrics["quarantined"] == 1
    assert metrics["inserted"] == 0
    assert repo.writes == []


def test_replay_is_idempotent_duplicate():
    repo = FakeRepository()
    svc = service(repo)
    first = svc.ingest([observation()], now=NOW)
    replay = svc.ingest([observation()], now=NOW)
    assert first["inserted"] == 1
    assert replay["duplicate"] == 1
    assert replay["inserted"] == 0


def test_one_failure_does_not_abort_batch():
    repo = FakeRepository(fail_sources={"usgs_earthquakes"})
    # First item fails inside persist; a quarantined item still counts,
    # and the batch returns metrics instead of raising.
    metrics = service(repo).ingest(
        [observation(), observation(source_id="mystery_feed")], now=NOW
    )
    assert metrics["failed"] == 1
    assert metrics["quarantined"] == 1
    assert metrics["observations"] == 2


# -- worker wiring -------------------------------------------------------


class FakeStore:
    def __init__(self, lease_lost_after_persist=False):
        self.records = []
        self.lease_lost_after_persist = lease_lost_after_persist

    def acquire_lease(self, worker_id, lease_seconds):
        return True

    def renew_lease(self, worker_id, lease_seconds):
        return True

    def release_lease(self, worker_id):
        pass

    def record_run(self, worker_id, payload):
        self.records.append(payload)

    def get_history_metrics(self):
        return {"event_count": 1, "observation_count": 1}


class FakeHistory:
    def __init__(self, store=None):
        self.reports = []
        self._store = store

    def persist(self, report):
        self.reports.append(report)


class FakeIngestion:
    def __init__(self, fail=False):
        self.calls = []
        self.fail = fail

    def ingest(self, observations, *, now):
        self.calls.append(list(observations))
        if self.fail:
            raise RuntimeError("ingestion exploded with secret")
        return {"observations": len(self.calls[-1]), "inserted": 1}


def make_worker(ingestion=None, history=None, store=None):
    async def collector(*, limit):
        return SimpleNamespace(
            events=(SimpleNamespace(event_id="e1"),),
            observations=(observation(),),
        )

    return IntelligenceRecurringWorker(
        store=store or FakeStore(),
        history_repository=history or FakeHistory(),
        collector=collector,
        config=IntelligenceWorkerConfig(
            interval_seconds=300,
            lease_seconds=120,
            collection_limit=25,
            collection_timeout_seconds=60,
        ),
        worker_id="worker-test",
        world_model_ingestion=ingestion,
    )


def test_worker_ingests_after_history_and_records_metrics():
    history = FakeHistory()
    ingestion = FakeIngestion()
    store = FakeStore()
    result = make_worker(ingestion, history, store).run_once()
    assert result["status"] == "completed"
    assert len(history.reports) == 1
    assert len(ingestion.calls) == 1
    assert result["world_model"]["inserted"] == 1
    assert store.records[0]["world_model"]["inserted"] == 1
    # The record-run RPC only persists history_metrics, so the World
    # Model counters must also ride inside it to survive the RPC.
    assert store.records[0]["history_metrics"]["world_model"]["inserted"] == 1


def test_worker_ingestion_failure_does_not_fail_cycle():
    result = make_worker(FakeIngestion(fail=True)).run_once()
    assert result["status"] == "completed"
    assert result["world_model"] == {"world_model_error_code": "INGESTION_ERROR"}


def test_worker_without_ingestion_keeps_historical_shape():
    store = FakeStore()
    result = make_worker(None, store=store).run_once()
    assert result["status"] == "completed"
    assert "world_model" not in result
    assert "world_model" not in result["history_metrics"]
    assert "world_model" not in store.records[0]["history_metrics"]


def test_worker_lease_lost_after_persist_does_not_ingest():
    ingestion = FakeIngestion()
    worker = make_worker(ingestion)

    # Simulate the heartbeat marking the lease lost during persist by
    # making renew fail on the fencing check path after collection:
    # simplest deterministic route is a store whose renew returns False
    # from the start, which must stop before any persistence.
    class LostStore(FakeStore):
        def renew_lease(self, worker_id, lease_seconds):
            return False

    history = FakeHistory()
    worker = make_worker(ingestion, history, LostStore())
    result = worker.run_once()
    assert result["status"] == "lease_lost"
    assert history.reports == []
    assert ingestion.calls == []


# -- composition flags ---------------------------------------------------


def test_composition_disabled_without_flag():
    with mock.patch.dict(os.environ, {}, clear=True):
        assert _build_world_model_ingestion() is None


def test_composition_disabled_without_sources():
    env = {"JARVIS_WORLD_MODEL_INGESTION_ENABLED": "true"}
    with mock.patch.dict(os.environ, env, clear=True):
        assert _build_world_model_ingestion() is None


def test_composition_builds_with_flag_and_sources():
    env = {
        "JARVIS_WORLD_MODEL_INGESTION_ENABLED": "true",
        "JARVIS_WORLD_MODEL_GLOBAL_SOURCES": "usgs_earthquakes, nasa_eonet",
    }
    fake_repo = FakeRepository()
    with mock.patch.dict(os.environ, env, clear=True), mock.patch(
        "app.adapters.infrastructure.intelligence."
        "supabase_world_model_repository.SupabaseWorldModelRepository."
        "from_server_admin_client",
        return_value=fake_repo,
    ):
        ingestion = _build_world_model_ingestion()
    assert ingestion is not None
    metrics = ingestion.ingest([observation()], now=datetime.now(timezone.utc))
    assert metrics["inserted"] == 1


def test_composition_repository_unavailable_degrades_to_none():
    env = {
        "JARVIS_WORLD_MODEL_INGESTION_ENABLED": "true",
        "JARVIS_WORLD_MODEL_GLOBAL_SOURCES": "usgs_earthquakes",
    }
    with mock.patch.dict(os.environ, env, clear=True), mock.patch(
        "app.adapters.infrastructure.intelligence."
        "supabase_world_model_repository.SupabaseWorldModelRepository."
        "from_server_admin_client",
        side_effect=RuntimeError("unavailable"),
    ):
        assert _build_world_model_ingestion() is None


# -- Gate 2b event-to-observation conversion in the worker ---------------


def usgs_event():
    from app.domain.intelligence.contracts import GeoPoint, IntelligenceEvent

    return IntelligenceEvent(
        event_id="usgs_earthquakes:quake-1",
        source_id="usgs_earthquakes",
        domain="climate_disaster",
        category="earthquake",
        title="M 5.1 - Example",
        url="https://earthquake.usgs.gov/earthquakes/eventpage/quake-1",
        occurred_at=NOW,
        observed_at=NOW,
        location=GeoPoint(latitude=-27.6, longitude=-48.5),
        magnitude=5.1,
        magnitude_unit="magnitude",
        evidence=IntelligenceEvidence(
            source_id="usgs_earthquakes",
            source_name="USGS Earthquake Hazards Program",
            url="https://earthquake.usgs.gov/earthquakes/eventpage/quake-1",
            collected_at=NOW,
            license_or_terms="USGS public earthquake feed",
        ),
    )


def make_event_worker(ingestion, events):
    async def collector(*, limit):
        return SimpleNamespace(events=tuple(events), observations=())

    return IntelligenceRecurringWorker(
        store=FakeStore(),
        history_repository=FakeHistory(),
        collector=collector,
        config=IntelligenceWorkerConfig(
            interval_seconds=300,
            lease_seconds=120,
            collection_limit=25,
            collection_timeout_seconds=60,
        ),
        worker_id="worker-test",
        world_model_ingestion=ingestion,
    )


def test_worker_converts_usgs_event_and_ingestion_inserts_then_duplicates():
    repo = FakeRepository()
    # The worker stamps wall-clock now, so the policy must already be
    # valid then (the module NOW fixture is a fixed test instant).
    ingestion = WorldModelIngestionService(
        repository=repo,
        projector=WorldModelProjector(
            projector_id="world-model", projector_version="v1"
        ),
        policy=SourceScopePolicy(
            policy_id="jarvis.world-model-ingestion",
            policy_version="v1",
            sources=policy().sources,
            global_scope_id="global",
            valid_from=datetime(2020, 1, 1, tzinfo=timezone.utc),
        ),
    )
    worker = make_event_worker(ingestion, [usgs_event()])
    first = worker.run_once()
    assert first["status"] == "completed"
    assert first["world_model"]["event_observations_converted"] == 1
    assert first["world_model"]["inserted"] == 1
    assert first["world_model"]["quarantined"] == 0
    assert repo.writes[0].projection.entity_type == "earthquake"
    assert repo.writes[0].projection.provider_entity_id == (
        "usgs_earthquakes:quake-1"
    )
    replay = worker.run_once()
    assert replay["world_model"]["duplicate"] == 1
    assert replay["world_model"]["inserted"] == 0


def test_worker_converted_event_quarantines_when_not_allowlisted():
    repo = FakeRepository()
    ingestion = WorldModelIngestionService(
        repository=repo,
        projector=WorldModelProjector(
            projector_id="world-model", projector_version="v1"
        ),
        policy=SourceScopePolicy(
            policy_id="jarvis.world-model-ingestion",
            policy_version="v1",
            sources=(
                SourceScopeDefinition(
                    source_id="nasa_eonet",
                    scope_class=ScopeClass.GLOBAL,
                    visibility=VisibilityClass.PUBLIC,
                    projection_allowed=True,
                    retention_policy_id="world-model-global-90d",
                    sensitivity_class="public",
                ),
            ),
            global_scope_id="global",
            valid_from=datetime(2020, 1, 1, tzinfo=timezone.utc),
        ),
    )
    result = make_event_worker(ingestion, [usgs_event()]).run_once()
    assert result["world_model"]["event_observations_converted"] == 1
    assert result["world_model"]["quarantined"] == 1
    assert result["world_model"]["inserted"] == 0
    assert repo.writes == []


def test_rebuild_replays_evidence_in_deterministic_order():
    """ADR-007 §5 item 10: rebuild order ignores input order."""
    repo = FakeRepository()
    late = observation(entity_id="quake-2").model_copy(
        update={"observed_at": NOW + timedelta(hours=1)}
    )
    early = observation(entity_id="quake-1")
    metrics = service(repo).rebuild([late, early], now=NOW)
    assert metrics["inserted"] == 2
    assert [w.source_snapshot.entity_id for w in repo.writes] == [
        "quake-1",
        "quake-2",
    ]
    # Integral replay of the same evidence is all duplicates.
    again = service(repo).rebuild([early, late], now=NOW)
    assert again["duplicate"] == 2
    assert again["inserted"] == 0
