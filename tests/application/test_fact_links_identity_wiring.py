"""WM-FACT-LINKS-IDENTITY-HMAC-WIRING-01: identity/HMAC gate wiring.

Proves evaluate_identity_match and prove_hmac_rotation are on the
deterministic persistence path (SupabaseFactLinksStore), fail-closed:
sensitive identifiers never persist in plaintext, missing key material
denies the whole batch before any write, key version is explicit,
old-key retirement requires complete re-hash proof, scope isolation
and idempotent replay stay intact. Test keys only; no production
secret is read or needed.
"""

from __future__ import annotations

from datetime import datetime, timezone

import pytest

from app.adapters.infrastructure.intelligence.supabase_fact_links_store import (
    FACT_LINKS_PERSISTENCE_ENV,
    SupabaseFactLinksStore,
)
from app.application.services.fact_links_identity import (
    HMAC_KEY_ENV,
    HMAC_KEY_VERSION_ENV,
    HmacKeyMaterial,
    IdentityDeniedError,
    IdentityPolicy,
    canonicalize_assertion_identity,
    parse_canonical_identity_key,
    prove_rotation_retirement,
    resolve_sensitive_identity,
)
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
)
from tests.adapters.infrastructure.intelligence.test_supabase_fact_links_store import (
    FakeClient,
)

NOW = datetime(2027, 1, 2, 12, 0, tzinfo=timezone.utc)
SCOPE = "global:public-news"
RAW_ID = "12345678901"
KEY_V1 = HmacKeyMaterial(key=b"unit-test-key-v1", version="v1")
KEY_V2 = HmacKeyMaterial(key=b"unit-test-key-v2", version="v2")


def _source() -> SourceRecord:
    return SourceRecord(
        source_id="src:example.gov.br",
        domain="example.gov.br",
        source_class=SourceClass.OFFICIAL,
        first_seen_at=NOW,
        last_seen_at=NOW,
        quarantined=False,
    )


def _assertion(entity_id: str, *, scope: str = SCOPE, key: str = "a1") -> Assertion:
    return Assertion(
        scope_id=scope,
        entity_id=entity_id,
        predicate="status",
        value=AssertionValue(text="active"),
        valid_from=NOW,
        observed_at=NOW,
        source_id="src:example.gov.br",
        evidence_ref="news-observation:abc",
        confidence=ObservationConfidenceProfile(
            source_reliability=ConfidenceDimension(
                value=0.9, method="source-class-default", version="1"
            )
        ),
        projector_id="test",
        projector_version="1",
        idempotency_key=key,
    )


def _canonical(raw: str = RAW_ID, *, scope: str = SCOPE, material=KEY_V1) -> str:
    return resolve_sensitive_identity(
        scope_id=scope,
        namespace="official-id",
        normalized_value=raw,
        key_material=material,
    ).canonical_key


# --- resolution: match stamps, non-match denies -------------------------


def test_sensitive_plaintext_canonicalized_with_explicit_version():
    gated = canonicalize_assertion_identity(
        _assertion(f"official-id:{RAW_ID}"), key_material=KEY_V1
    )
    assert RAW_ID not in gated.entity_id
    parsed = parse_canonical_identity_key(gated.entity_id)
    assert parsed is not None
    assert parsed.key_version == "v1"
    assert parsed.scope_id == SCOPE
    assert parsed.namespace == "official-id"
    identity = gated.confidence.identity_match_confidence
    assert identity is not None and identity.value == 1.0
    assert identity.method == "identity-namespace-match"
    # Other dimensions preserved; deterministic id untouched (replay).
    assert gated.confidence.source_reliability.value == 0.9
    assert gated.assertion_id == _assertion(f"official-id:{RAW_ID}").assertion_id


def test_missing_key_denies_and_never_leaks_raw_identifier():
    with pytest.raises(IdentityDeniedError) as excinfo:
        canonicalize_assertion_identity(_assertion(f"official-id:{RAW_ID}"))
    assert excinfo.value.reason == "hmac_key_unavailable"
    assert RAW_ID not in str(excinfo.value)


def test_ambiguous_candidate_count_denies():
    with pytest.raises(IdentityDeniedError) as excinfo:
        canonicalize_assertion_identity(
            _assertion(f"official-id:{RAW_ID}"),
            key_material=KEY_V1,
            candidate_count=2,
        )
    assert excinfo.value.reason == "ambiguous_cardinality"


def test_non_sensitive_gazetteer_reference_passes_with_identity_null():
    original = _assertion("index:ibovespa")
    gated = canonicalize_assertion_identity(original)  # no key needed
    assert gated is original
    assert gated.confidence.identity_match_confidence is None


def test_scope_isolation_same_identifier_different_canonical_key():
    assert _canonical(scope="scope-a") != _canonical(scope="scope-b")
    # A canonical key minted for another scope is denied, never crossed.
    foreign = _canonical(scope="scope-b")
    with pytest.raises(IdentityDeniedError) as excinfo:
        canonicalize_assertion_identity(
            _assertion(foreign, scope="scope-a"), key_material=KEY_V1
        )
    assert excinfo.value.reason == "canonical_key_scope_mismatch"


def test_malformed_canonical_key_denies():
    for bad in ("hmac:v1:official-id:nothex", "hmac::x:official-id:" + "0" * 64):
        with pytest.raises(IdentityDeniedError):
            canonicalize_assertion_identity(_assertion(bad), key_material=KEY_V1)


def test_already_canonical_passes_without_confidence_upgrade():
    canonical = _canonical()
    gated = canonicalize_assertion_identity(_assertion(canonical))
    assert gated.entity_id == canonical
    # Pass-through does not stamp identity: only a resolution with the
    # active key proves the match.
    assert gated.confidence.identity_match_confidence is None


def test_key_material_env_requires_key_and_version():
    assert HmacKeyMaterial.from_env({}) is None
    assert HmacKeyMaterial.from_env({HMAC_KEY_ENV: "k"}) is None
    assert HmacKeyMaterial.from_env({HMAC_KEY_VERSION_ENV: "v1"}) is None
    material = HmacKeyMaterial.from_env(
        {HMAC_KEY_ENV: "unit-key", HMAC_KEY_VERSION_ENV: "v9"}
    )
    assert material is not None and material.version == "v9"
    assert "unit-key" not in repr(material)


def test_policy_rejects_sensitive_outside_allowlist():
    with pytest.raises(ValueError):
        IdentityPolicy(
            allowlisted_namespaces=frozenset({"other"}),
            sensitive_namespaces=frozenset({"official-id"}),
        )


# --- store path: denied batch writes nothing, replay intact -------------


def test_store_denies_sensitive_batch_before_any_write():
    client = FakeClient()
    store = SupabaseFactLinksStore(client)  # no key material
    with pytest.raises(IdentityDeniedError):
        store.persist_ingestion(
            sources=(_source(),),
            assertions=(_assertion(f"official-id:{RAW_ID}"),),
            scope_id=SCOPE,
            now=NOW,
        )
    assert client.tables == {}  # sources included: no partial batch


def test_store_persists_only_canonical_and_replay_is_duplicate():
    client = FakeClient()
    store = SupabaseFactLinksStore(client, hmac_key_material=KEY_V1)
    batch = dict(
        sources=(_source(),),
        assertions=(_assertion(f"official-id:{RAW_ID}"),),
        scope_id=SCOPE,
        now=NOW,
    )
    first = store.persist_ingestion(**batch)
    assert first["assertions"] == 1
    stored = store.load_assertions(SCOPE)
    assert len(stored) == 1
    assert stored[0].entity_id == _canonical()
    assert RAW_ID not in stored[0].entity_id
    assert stored[0].confidence.identity_match_confidence.value == 1.0
    replay = store.persist_ingestion(**batch)
    assert replay["assertions"] == 0
    assert len(store.load_assertions(SCOPE)) == 1


def test_store_gates_relation_and_evaluation_references():
    client = FakeClient()
    store = SupabaseFactLinksStore(client, hmac_key_material=KEY_V1)
    relation = Relation(
        scope_id=SCOPE,
        subject_ref=f"official-id:{RAW_ID}",
        relation_type=RelationType.CORROBORATES,
        object_ref="index:ibovespa",
        method="test",
        method_version="1",
        evidence_refs=("news-observation:abc",),
        window_start=NOW,
        window_end=NOW,
        idempotency_key="rel-1",
    )
    evaluation = LinkEvaluation(
        scope_id=SCOPE,
        subject_refs=(f"official-id:{RAW_ID}",),
        window_start=NOW,
        window_end=NOW,
        sources_checked=("src:example.gov.br",),
        coverage=0.5,
        method="test",
        method_version="1",
        result=LinkEvaluationResult.NO_LINK_FOUND,
        evaluated_at=NOW,
        idempotency_key="eval-1",
    )
    store.persist_ingestion(
        sources=(_source(),),
        assertions=(),
        scope_id=SCOPE,
        now=NOW,
        relations=(relation,),
        evaluations=(evaluation,),
    )
    for table in ("world_relations", "world_link_evaluations"):
        rows = list(client.tables[table].values())
        assert rows and RAW_ID not in str(rows)
        assert _canonical() in str(rows)


def test_store_factory_loads_key_material_from_env(monkeypatch):
    monkeypatch.setenv(FACT_LINKS_PERSISTENCE_ENV, "true")
    monkeypatch.setenv(HMAC_KEY_ENV, "unit-test-key-v1")
    monkeypatch.setenv(HMAC_KEY_VERSION_ENV, "v1")
    store = SupabaseFactLinksStore.from_env_if_enabled(FakeClient())
    assert store is not None
    counts = store.persist_ingestion(
        sources=(_source(),),
        assertions=(_assertion(f"official-id:{RAW_ID}"),),
        scope_id=SCOPE,
        now=NOW,
    )
    assert counts["assertions"] == 1


# --- rotation: retirement only after complete proof ---------------------


def _rehash_map(raw_ids, *, scope: str = SCOPE) -> dict[str, str]:
    return {
        _canonical(raw, scope=scope, material=KEY_V1): _canonical(
            raw, scope=scope, material=KEY_V2
        )
        for raw in raw_ids
    }


def test_rotation_complete_proof_allows_retirement():
    expected = frozenset({_canonical("111"), _canonical("222")})
    proof = prove_rotation_retirement(
        expected_canonical_keys=expected,
        rehash_map=_rehash_map(["111", "222"]),
        old_key_version="v1",
        new_key_version="v2",
    )
    assert proof.retire_old_key_allowed is True
    assert proof.missing_count == 0


def test_rotation_partial_or_empty_proof_denies_retirement():
    expected = frozenset({_canonical("111"), _canonical("222")})
    with pytest.raises(IdentityDeniedError) as excinfo:
        prove_rotation_retirement(
            expected_canonical_keys=expected,
            rehash_map=_rehash_map(["111"]),
            old_key_version="v1",
            new_key_version="v2",
        )
    assert excinfo.value.proof.missing_count == 1
    with pytest.raises(IdentityDeniedError):
        prove_rotation_retirement(
            expected_canonical_keys=frozenset(),
            rehash_map={},
            old_key_version="v1",
            new_key_version="v2",
        )


def test_rotation_version_mix_and_same_version_deny():
    expected = frozenset({_canonical("111")})
    with pytest.raises(IdentityDeniedError):
        prove_rotation_retirement(
            expected_canonical_keys=expected,
            rehash_map=_rehash_map(["111"]),
            old_key_version="v1",
            new_key_version="v1",
        )
    # Rehash pair whose new key is still minted by the old version.
    stale = {_canonical("111"): _canonical("111", material=KEY_V1)}
    with pytest.raises(IdentityDeniedError):
        prove_rotation_retirement(
            expected_canonical_keys=expected,
            rehash_map=stale,
            old_key_version="v1",
            new_key_version="v2",
        )


def test_store_verify_rotation_reads_expected_set_from_storage():
    client = FakeClient()
    store = SupabaseFactLinksStore(client, hmac_key_material=KEY_V1)
    store.persist_ingestion(
        sources=(_source(),),
        assertions=(
            _assertion("official-id:111", key="a1"),
            _assertion("official-id:222", key="a2"),
        ),
        scope_id=SCOPE,
        now=NOW,
    )
    assert store.stored_hmac_canonical_keys(SCOPE, key_version="v1") == frozenset(
        {_canonical("111"), _canonical("222")}
    )
    # Partial rehash cannot retire by omitting a stored record.
    with pytest.raises(IdentityDeniedError):
        store.verify_hmac_rotation(
            SCOPE,
            old_key_version="v1",
            new_key_version="v2",
            rehash_map=_rehash_map(["111"]),
        )
    proof = store.verify_hmac_rotation(
        SCOPE,
        old_key_version="v1",
        new_key_version="v2",
        rehash_map=_rehash_map(["111", "222"]),
    )
    assert proof.retire_old_key_allowed is True
    # Scope with no stored keys proves nothing.
    with pytest.raises(IdentityDeniedError):
        store.verify_hmac_rotation(
            "empty-scope",
            old_key_version="v1",
            new_key_version="v2",
            rehash_map={},
        )


def test_sensitive_namespace_variants_cannot_smuggle_plaintext():
    for bad in (
        f"Official-ID:{RAW_ID}",
        f" official-id:{RAW_ID}",
        "official-id:",
        "official-id",
    ):
        with pytest.raises(IdentityDeniedError):
            canonicalize_assertion_identity(
                _assertion(bad), key_material=KEY_V1
            )
