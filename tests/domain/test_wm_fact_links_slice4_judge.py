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
    # F1: a bare count proves no declared chain, so it never sustains.
    assert judge_cluster(pair, sustaining_origin_count=2).status is RelationStatus.CANDIDATE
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


# --- Approved design 27/12/2026: identity/assertion methods ---------

from app.domain.intelligence.fact_links import (  # noqa: E402
    OriginEvidence,
    assertion_confidence_dimension,
    evaluate_identity_match,
    independent_origin_groups,
    prove_hmac_rotation,
)

ALLOW = frozenset({"official-id"})


def test_identity_namespace_not_allowlisted_is_null_no_merge():
    r = evaluate_identity_match(scope_id="global", namespace="name", normalized_value="x",
                                allowlisted_namespaces=ALLOW, candidate_count=1,
                                official_identifier=True)
    assert r.dimension is None and r.canonical_key is None


def test_identity_sensitive_without_key_is_null_nothing_in_clear():
    r = evaluate_identity_match(scope_id="global", namespace="official-id", normalized_value="123",
                                allowlisted_namespaces=ALLOW, candidate_count=1,
                                official_identifier=True, sensitive=True)
    assert r.dimension is None and r.canonical_key is None


def test_identity_official_unique_is_one_with_method():
    r = evaluate_identity_match(scope_id="global", namespace="official-id", normalized_value="123",
                                allowlisted_namespaces=ALLOW, candidate_count=1,
                                official_identifier=True, sensitive=True,
                                hmac_key=b"test-key", hmac_key_version="v1")
    assert r.dimension.value == 1.0
    assert r.dimension.method == "identity-namespace-match"
    assert "123" not in r.canonical_key


def test_identity_ambiguous_or_name_match_is_candidate_null():
    amb = evaluate_identity_match(scope_id="global", namespace="official-id", normalized_value="1",
                                  allowlisted_namespaces=ALLOW, candidate_count=2,
                                  official_identifier=True)
    assert amb.dimension is None
    name = evaluate_identity_match(scope_id="global", namespace="official-id", normalized_value="x",
                                   allowlisted_namespaces=ALLOW, candidate_count=1,
                                   official_identifier=False)
    assert name.is_candidate and name.dimension is None


def test_hmac_rotation_retires_old_key_only_after_proof():
    partial = prove_hmac_rotation(expected_canonical_keys=frozenset({"a", "b"}),
                                  rehashed_canonical_keys=frozenset({"a"}))
    assert partial.retire_old_key_allowed is False and partial.missing_count == 1
    full = prove_hmac_rotation(expected_canonical_keys=frozenset({"a", "b"}),
                               rehashed_canonical_keys=frozenset({"a", "b"}))
    assert full.retire_old_key_allowed is True


def _origin(oid, chain=None, sustain=True):
    return OriginEvidence(origin_id=oid, chain_id=chain, can_sustain=sustain)


def test_same_chain_counts_once_undeclared_weighs_less():
    groups, weight = independent_origin_groups(
        (_origin("o1", "agency-x"), _origin("o2", "agency-x")))
    assert groups == 1 and weight == 1.0
    groups2, weight2 = independent_origin_groups((_origin("o1"), _origin("o2")))
    assert groups2 == 2 and weight2 == 1.0  # undeclared: half each
    declared = assertion_confidence_dimension(
        origins=(_origin("o1", "a"), _origin("o2", "b")),
        has_declared_validity=True, has_sustaining_counterevidence=False,
        identity_known=True)
    undeclared = assertion_confidence_dimension(
        origins=(_origin("o1"), _origin("o2")),
        has_declared_validity=True, has_sustaining_counterevidence=False,
        identity_known=True)
    assert declared.method == "assertion-independent-corroboration"
    assert declared.value > undeclared.value


def test_assertion_confidence_null_cases():
    base = dict(has_declared_validity=True,
                has_sustaining_counterevidence=False, identity_known=True)
    assert assertion_confidence_dimension(
        origins=(_origin("o1", sustain=False),), **base) is None
    assert assertion_confidence_dimension(
        origins=(_origin("o1"),), **{**base, "has_declared_validity": False}) is None
    assert assertion_confidence_dimension(
        origins=(_origin("o1"),),
        **{**base, "has_sustaining_counterevidence": True}) is None
    # Identity null: assertion inherits nothing.
    assert assertion_confidence_dimension(
        origins=(_origin("o1"), _origin("o2")),
        **{**base, "identity_known": False}) is None


def test_judge_same_chain_never_supported_two_chains_supported():
    pair = (_assertion("a"), _assertion("b"))
    same = judge_cluster(pair, origins=(_origin("o1", "agency-x"),
                                        _origin("o2", "agency-x")))
    assert same.status is RelationStatus.CANDIDATE
    assert same.sustaining_origin_count == 1
    two = judge_cluster(pair, origins=(_origin("o1", "agency-x"),
                                       _origin("o2", "agency-y")))
    assert two.status is RelationStatus.SUPPORTED
    assert two.assertion_confidence is not None


def test_quarantined_contender_recorded_not_contradicted():
    sustaining = _assertion("a", 5.0)
    quarantined = _assertion("q", 9.0)
    j = judge_cluster(
        (sustaining, quarantined),
        origins=(_origin("o1", "x"), _origin("o2", "y")),
        sustaining_source_ids=frozenset({sustaining.source_id}),
    )
    assert j.contradicted is False
    assert j.quarantined_contender_ids == (quarantined.assertion_id,)


def test_identity_same_identifier_different_scope_no_link():
    a = evaluate_identity_match(scope_id="s1", namespace="official-id",
                                normalized_value="1", allowlisted_namespaces=ALLOW,
                                candidate_count=1, official_identifier=True)
    b = evaluate_identity_match(scope_id="s2", namespace="official-id",
                                normalized_value="1", allowlisted_namespaces=ALLOW,
                                candidate_count=1, official_identifier=True)
    assert a.canonical_key != b.canonical_key


def test_f1_unknown_chain_never_sustains_supported():
    """Buffy audit F1: unknown chain reduces, never sustains alone."""
    pair = (_assertion("a"), _assertion("b"))
    two_unknown = judge_cluster(pair, origins=(_origin("o1"), _origin("o2")))
    assert two_unknown.status is RelationStatus.CANDIDATE
    assert two_unknown.declared_chain_origin_count == 0
    assert two_unknown.unknown_chain_origin_ids == ("o1", "o2")
    # Unknown still counts, with reduced confidence, not excluded.
    assert two_unknown.assertion_confidence is not None
    assert two_unknown.assertion_confidence.value == 0.5
    one_each = judge_cluster(pair, origins=(_origin("o1", "agency-x"),
                                            _origin("o2")))
    assert one_each.status is RelationStatus.CANDIDATE
    assert one_each.declared_chain_origin_count == 1
    assert one_each.unknown_chain_origin_ids == ("o2",)
    # Quarantined unknown origins are not named as sustaining.
    quarantined = judge_cluster(
        pair, origins=(_origin("o1", "agency-x"), _origin("o2", "agency-y"),
                       _origin("o3", sustain=False)))
    assert quarantined.status is RelationStatus.SUPPORTED
    assert quarantined.unknown_chain_origin_ids == ()
    assert quarantined.declared_chain_origin_count == 2
