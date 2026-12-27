"""Slice 4 judge + decisions 27/12/2026 (Claude review A-G)."""
from datetime import datetime, timedelta, timezone

from app.application.services.news_fact_ingestion import (
    NewsFactIngestor,
    title_similarity,
)
from app.domain.intelligence.contracts import (
    ConfidenceDimension,
    ObservationConfidenceProfile,
)
from app.domain.intelligence.fact_links import (
    Assertion,
    AssertionValue,
    RelationStatus,
    judge_cluster,
    project_assertions,
)

T0 = datetime(2026, 12, 27, 10, tzinfo=timezone.utc)
SCOPE = "global:public-news"


def _profile(full=True):
    dim = ConfidenceDimension(value=0.9, method="m", version="1")
    return ObservationConfidenceProfile(
        source_reliability=dim,
        observation_confidence=dim,
        identity_match_confidence=dim if full else None,
        assertion_confidence=dim if full else None,
    )


def _assertion(key, value=5.0, valid_from=T0, full=True):
    return Assertion(
        scope_id=SCOPE, entity_id="currency:usd-brl", predicate="price",
        value=AssertionValue(number=value, unit="BRL"),
        valid_from=valid_from, observed_at=valid_from,
        source_id=f"src:{key}.example", evidence_ref=f"news:{key}",
        confidence=_profile(full), projector_id="test", projector_version="1",
        idempotency_key=key,
    )


def test_judge_never_supported_with_null_dimension():
    j = judge_cluster((_assertion("a", full=False), _assertion("b", full=False)),
                      sustaining_origin_count=3)
    assert j.status is RelationStatus.CANDIDATE


def test_judge_supported_needs_quorum_and_no_counterevidence():
    pair = (_assertion("a"), _assertion("b"))
    assert judge_cluster(pair, sustaining_origin_count=1).status is RelationStatus.CANDIDATE
    assert judge_cluster(pair, sustaining_origin_count=2).status is RelationStatus.SUPPORTED
    assert judge_cluster(pair, sustaining_origin_count=2,
                         has_counterevidence=True).status is RelationStatus.CANDIDATE


def test_temporal_conflict_is_contradiction():
    a = _assertion("a", 5.0, T0)
    b = _assertion("b", 6.0, T0 + timedelta(hours=1))
    entry = project_assertions((a, b), scope_id=SCOPE,
                               now=T0 + timedelta(hours=2)).current_state[0]
    assert entry.contradicted is True
    assert entry.vigente_assertion_id is None
    assert set(entry.contending_assertion_ids) == {a.assertion_id, b.assertion_id}


def test_same_valid_from_conflict_keeps_both_candidate():
    j = judge_cluster((_assertion("a", 5.0), _assertion("b", 6.0)),
                      sustaining_origin_count=2)
    assert j.contradicted is True
    assert j.status is RelationStatus.CANDIDATE
    assert len(j.assertion_ids) == 2


def test_quarantined_origins_never_form_quorum():
    ing = NewsFactIngestor()
    items = [
        ("economia", {"title": f"Ibovespa fecha em alta de 1,24% recorde {w}",
                      "source": f"V{i}", "url": f"https://v{i}.example/{i}",
                      "published_at": "2026-12-27T10:00:00Z"})
        for i, w in enumerate(["historico", "anual", "mensal"])
    ]
    ing.ingest_items(items, observed_at=T0)
    assert ing.independent_origin_count("index:ibovespa", "percent_change") == 0


def test_short_title_token_set_is_not_same_origin():
    assert title_similarity("Dólar sobe", "sobe Dólar") == 0.0
    assert title_similarity("Dólar sobe", "Dólar sobe") == 1.0


def test_touched_sources_carry_items_seen():
    ing = NewsFactIngestor()
    item = ("economia", {"title": "Ibovespa fecha em alta de 1,24% e renova recorde",
                         "source": "V", "url": "https://v.example/1",
                         "published_at": "2026-12-27T10:00:00Z"})
    ing.ingest_items([item], observed_at=T0)
    item2 = ("economia", {"title": "Ibovespa sobe 0,50% impulsionado por bancos",
                          "source": "V", "url": "https://v.example/2",
                          "published_at": "2026-12-27T11:00:00Z"})
    result = ing.ingest_items([item2], observed_at=T0)
    assert result.new_sources == ()
    assert result.touched_sources[0].items_seen == 2
