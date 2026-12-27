"""Source-chain completion (WM-FACT-LINKS-01, owner decisions
2026-12-27; Claude tests a-g as criterion).

a. Distinct declared chains count as two independent origins.
b. Same declared chain counts once, however many outlets.
c. Unknown chain: reduced weight, named, never sustains alone,
   never excluded from evidence counting.
d. Empty curated map: no domain inference -- subdomains of one
   parent and look-alike domains stay honestly unknown.
e. Curated entry requires evidence; declared attribution fills
   chain_id/status/method/version at observation and source,
   before origin grouping; late evidence upgrades, empty policy
   never erases a declared chain.
f. Persistence roundtrip carries the chain columns (store unit;
   disposable-Postgres proof lives in the e2e module).
g. Agency rewrite with low title similarity is NOT grouped as
   same origin today -- declared limitation, registered as a
   strict xfail so fixing it forces this test to be revisited.
"""

from __future__ import annotations

from datetime import datetime, timezone

import pytest
from pydantic import ValidationError

from app.adapters.infrastructure.intelligence.supabase_fact_links_store import (
    SupabaseFactLinksStore,
)
from app.application.services.news_fact_ingestion import (
    CHAIN_POLICY_METHOD,
    EMPTY_CHAIN_POLICY,
    ChainPolicyEntry,
    NewsFactIngestor,
    SourceChainPolicy,
    title_similarity,
)
from app.domain.intelligence.fact_links import (
    ChainStatus,
    OriginEvidence,
    SourceRecord,
    independent_origin_groups,
)

NOW = datetime(2026, 12, 27, 13, 0, tzinfo=timezone.utc)

POLICY = SourceChainPolicy(
    version="2",
    entries={
        "agenciaestado.com.br": ChainPolicyEntry(
            chain_id="chain:agencia-estado",
            evidence_ref="ledger:claude-source-chain-review-2026-12-27",
        ),
        "broadcast.example": ChainPolicyEntry(
            chain_id="chain:agencia-estado",
            evidence_ref="ledger:claude-source-chain-review-2026-12-27",
        ),
        "reuters.example": ChainPolicyEntry(
            chain_id="chain:reuters",
            evidence_ref="ledger:claude-source-chain-review-2026-12-27",
        ),
    },
)


def _item(title: str, url: str, source: str = "Veículo") -> tuple[str, dict]:
    return ("economia", {"title": title, "source": source, "url": url})


def test_a_distinct_declared_chains_two_origins() -> None:
    origins = (
        OriginEvidence(origin_id="o1", chain_id="chain:a", can_sustain=True),
        OriginEvidence(origin_id="o2", chain_id="chain:b", can_sustain=True),
    )
    assert independent_origin_groups(origins) == (2, 2.0)


def test_b_same_declared_chain_counts_once() -> None:
    origins = (
        OriginEvidence(origin_id="o1", chain_id="chain:a", can_sustain=True),
        OriginEvidence(origin_id="o2", chain_id="chain:a", can_sustain=True),
        OriginEvidence(origin_id="o3", chain_id="chain:a", can_sustain=True),
    )
    assert independent_origin_groups(origins) == (1, 1.0)


def test_c_unknown_chain_reduced_never_excluded() -> None:
    origins = (
        OriginEvidence(origin_id="o1", chain_id=None, can_sustain=True),
        OriginEvidence(origin_id="o2", chain_id="chain:a", can_sustain=True),
    )
    groups, weight = independent_origin_groups(origins)
    assert groups == 2  # unknown still counts as evidence
    assert weight == 1.5  # ...at half weight, never full


def test_d_empty_map_no_domain_inference() -> None:
    assert EMPTY_CHAIN_POLICY.entries == {}
    for domain in (
        "agenciaestado.com.br",
        "www.agenciaestado.com.br",
        "noticias.agenciaestado.com.br",
        "agencia-estado.example",
    ):
        assignment = EMPTY_CHAIN_POLICY.assign(domain)
        assert assignment.chain_status is ChainStatus.UNKNOWN
        assert assignment.chain_id is None
        assert assignment.chain_method == CHAIN_POLICY_METHOD
    ingestor = NewsFactIngestor()
    result = ingestor.ingest_items(
        [_item("Ibovespa sobe 1,24% hoje", "https://agenciaestado.com.br/a")],
        observed_at=NOW,
    )
    source = result.touched_sources[0]
    assert source.chain_status is ChainStatus.UNKNOWN
    assert source.chain_id is None


def test_e_curated_entry_requires_evidence_and_fills_fields() -> None:
    with pytest.raises(ValidationError):
        ChainPolicyEntry(chain_id="chain:x", evidence_ref="")
    ingestor = NewsFactIngestor(chain_policy=POLICY)
    result = ingestor.ingest_items(
        [
            _item(
                "Ibovespa sobe 1,24% hoje",
                "https://agenciaestado.com.br/a",
                "Agência Estado",
            )
        ],
        observed_at=NOW,
    )
    observation = result.observations[0]
    assert observation.chain_id == "chain:agencia-estado"
    assert observation.chain_status is ChainStatus.DECLARED
    assert observation.chain_method == CHAIN_POLICY_METHOD
    assert observation.chain_version == "2"
    source = result.touched_sources[0]
    assert source.chain_id == "chain:agencia-estado"
    assert source.chain_status is ChainStatus.DECLARED
    assert source.chain_version == "2"


def test_e_late_evidence_upgrades_empty_policy_never_erases() -> None:
    ingestor = NewsFactIngestor()
    ingestor.ingest_items(
        [_item("Ibovespa sobe 1,24% hoje", "https://agenciaestado.com.br/a")],
        observed_at=NOW,
    )
    assert ingestor.sources[0].chain_status is ChainStatus.UNKNOWN
    ingestor.chain_policy = POLICY
    ingestor.ingest_items(
        [_item("Dólar cai 0,50% hoje", "https://agenciaestado.com.br/b")],
        observed_at=NOW,
    )
    assert ingestor.sources[0].chain_status is ChainStatus.DECLARED
    ingestor.chain_policy = EMPTY_CHAIN_POLICY
    ingestor.ingest_items(
        [_item("Euro sobe 0,30% hoje", "https://agenciaestado.com.br/c")],
        observed_at=NOW,
    )
    # Declared chain on record is never silently erased.
    assert ingestor.sources[0].chain_id == "chain:agencia-estado"


def test_e_declared_without_method_rejected() -> None:
    with pytest.raises(ValidationError):
        SourceRecord(
            source_id="src:x.example",
            domain="x.example",
            first_seen_at=NOW,
            last_seen_at=NOW,
            chain_id="chain:x",
            chain_status=ChainStatus.DECLARED,
        )
    with pytest.raises(ValidationError):
        SourceRecord(
            source_id="src:x.example",
            domain="x.example",
            first_seen_at=NOW,
            last_seen_at=NOW,
            chain_id="chain:x",
            chain_status=ChainStatus.UNKNOWN,
        )


class _Response:
    def __init__(self, data):
        self.data = data


class _Query:
    def __init__(self, client, table):
        self._client, self._table = client, table
        self._rows = self._on_conflict = None
        self._ignore = False

    def upsert(self, rows, on_conflict=None, ignore_duplicates=False):
        self._rows, self._on_conflict, self._ignore = rows, on_conflict, ignore_duplicates
        return self

    def select(self, *_args):
        return self

    def eq(self, *_args):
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
        return _Response(list(store.values()))


class _FakeClient:
    def __init__(self):
        self.tables: dict[str, dict] = {}

    def table(self, name):
        return _Query(self, name)


def test_f_persistence_roundtrip_chain_columns() -> None:
    ingestor = NewsFactIngestor(chain_policy=POLICY)
    ingestor.ingest_items(
        [
            _item("Ibovespa sobe 1,24% hoje", "https://agenciaestado.com.br/a"),
            _item("Dólar cai 0,50% hoje", "https://desconhecido.example/b"),
        ],
        observed_at=NOW,
    )
    store = SupabaseFactLinksStore(_FakeClient())
    store.upsert_sources(ingestor.sources)
    loaded = {s.domain: s for s in store.load_sources()}
    declared = loaded["agenciaestado.com.br"]
    assert declared.chain_id == "chain:agencia-estado"
    assert declared.chain_status is ChainStatus.DECLARED
    assert declared.chain_method == CHAIN_POLICY_METHOD
    assert declared.chain_version == "2"
    unknown = loaded["desconhecido.example"]
    assert unknown.chain_id is None
    assert unknown.chain_status is ChainStatus.UNKNOWN
    assert unknown.chain_method == CHAIN_POLICY_METHOD


@pytest.mark.xfail(
    strict=True,
    reason=(
        "Declared limitation (owner decision 2026-12-27): agency "
        "rewrite with title similarity below 0.8 is not grouped as "
        "same origin yet; chain declaration mitigates corroboration "
        "counting but text-level rewrite detection is future work."
    ),
)
def test_g_agency_rewrite_low_similarity_same_origin() -> None:
    original = "Banco Central mantém taxa de juros em decisão unânime"
    rewrite = "Copom decide deixar Selic parada pela terceira vez seguida"
    assert title_similarity(original, rewrite) >= 0.8
