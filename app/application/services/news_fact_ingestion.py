"""Desktop news flow -> fact-link assertions (WM-FACT-LINKS-01, slice 2).

The Jarvis desktop already brings news from many areas continuously
(``jarvis_daily_briefing``: Google News RSS per topic, title/source/time/
link). This module is the layer that turns that flow into registered
facts, under the design approved 2026-12-26 (A2 + B1 + C1) and the
owner's correction: sources are NOT a fixed list.

Pipeline, deterministic only (the LLM extractor/proposer is slice 6):

1. Each briefing item becomes an immutable raw observation with a
   content hash. Replaying the same item is a duplicate, not a new fact.
2. A publisher seen for the first time registers itself dynamically.
   Class inference uses deterministic domain signals only, and
   its reliability comes from the B1 policy of slice 1: an
   unknown source is born at 0.20 in confidence quarantine -- it enters
   as evidence and sustains nothing.
3. Deterministic extraction: a small versioned gazetteer (countries,
   cities, companies, indices, commodities), PT-BR numbers/units/
   percents, and a closed-vocabulary predicate only when the pattern
   is unambiguous. What does not resolve stays as residue for slice 6;
   it is never guessed into an assertion.
4. Deduplication and same-origin detection: exact hash plus title
   shingle similarity. The same text in N outlets is ONE origin with N
   propagation records; corroboration counts origins, never
   republications.

Limits declared: no new persistence (DDL is slice 3, the owner's
gate), no production activation, no env/flag change. State lives in
the ingestor instance (process memory); a restart replays the flow
idempotently because every identifier is derived from content hashes.
"""

from __future__ import annotations

import hashlib
import re
import unicodedata
from datetime import datetime, timezone
from typing import Any, Iterable, Mapping, Optional
from urllib.parse import urlsplit

from pydantic import BaseModel, ConfigDict, Field

from app.domain.intelligence.contracts import (
    ConfidenceDimension,
    ObservationConfidenceProfile,
)
from app.domain.intelligence.fact_links import (
    Assertion,
    AssertionValue,
    ChainStatus,
    SourceClass,
    SourceRecord,
    source_class_reliability,
    source_id_for_domain,
)

INGESTOR_ID = "news-fact-ingestion"
INGESTOR_VERSION = "1"
GAZETTEER_VERSION = "1"
EXTRACTION_METHOD = "deterministic-headline-extraction"
EXTRACTION_VERSION = "1"
COMPLETENESS_METHOD = "extraction-completeness"
COMPLETENESS_VERSION = "1"
# Approved design 27/12/2026: identity (identity-namespace-match v1)
# and assertion (assertion-independent-corroboration v1) confidence
# are judged later by the cluster judge, never baked into the
# producer profile. A gazetteer name match is an IdentityCandidate
# with null identity; corroboration is unknown at production time.

# Title-similarity threshold for same-origin grouping. Declared policy,
# versioned with the ingestor; republications of one wire text sit far
# above it, distinct stories about one entity sit far below.
SAME_ORIGIN_SIMILARITY_THRESHOLD = 0.8

# Source-chain policy (owner decision 2026-12-27): curated map,
# entry only by evidence, starts EMPTY, never inferred from the
# domain. A domain absent from the map is honestly chain-unknown:
# reduced corroboration weight, never sustains supported alone,
# never excluded. Adding an entry requires its evidence reference
# and a policy version bump; the map restricts nothing -- every
# source still enters as evidence (B1).
CHAIN_POLICY_METHOD = "curated-evidence-chain-map"
CHAIN_POLICY_VERSION = "1"


class ChainAssignment(BaseModel):
    """Chain attribution for one publisher domain, before grouping."""

    model_config = ConfigDict(frozen=True, extra="forbid")
    chain_id: Optional[str] = Field(default=None, min_length=1, max_length=200)
    chain_status: ChainStatus = ChainStatus.UNKNOWN
    chain_method: str = Field(default=CHAIN_POLICY_METHOD, min_length=1, max_length=80)
    chain_version: str = Field(default=CHAIN_POLICY_VERSION, min_length=1, max_length=20)


class ChainPolicyEntry(BaseModel):
    """One curated domain -> chain mapping, evidence mandatory."""

    model_config = ConfigDict(frozen=True, extra="forbid")
    chain_id: str = Field(min_length=1, max_length=200)
    evidence_ref: str = Field(min_length=1, max_length=500)


class SourceChainPolicy(BaseModel):
    """Versioned server-side chain map; empty by construction."""

    model_config = ConfigDict(frozen=True, extra="forbid")
    version: str = Field(default=CHAIN_POLICY_VERSION, min_length=1, max_length=20)
    entries: dict[str, ChainPolicyEntry] = Field(default_factory=dict)

    def assign(self, domain: str) -> ChainAssignment:
        normalized = domain.strip().lower().removeprefix("www.")
        entry = self.entries.get(normalized)
        if entry is None:
            return ChainAssignment(chain_version=self.version)
        return ChainAssignment(
            chain_id=entry.chain_id,
            chain_status=ChainStatus.DECLARED,
            chain_version=self.version,
        )


EMPTY_CHAIN_POLICY = SourceChainPolicy()


# ---------------------------------------------------------------------------
# Raw observation: the immutable evidence record for one briefing item.
# ---------------------------------------------------------------------------


class RawNewsObservation(BaseModel):
    """One headline item exactly as the desktop flow delivered it."""

    model_config = ConfigDict(frozen=True, extra="forbid")
    scope_id: str = Field(min_length=1, max_length=200)
    topic_id: str = Field(min_length=1, max_length=80)
    title: str = Field(min_length=1, max_length=500)
    source_name: str = Field(default="", max_length=200)
    url: str = Field(min_length=1, max_length=1000)
    publisher_domain: str = Field(min_length=1, max_length=253)
    source_id: str = Field(min_length=1, max_length=200)
    published_at: Optional[datetime] = None
    observed_at: datetime
    content_hash: str = Field(min_length=64, max_length=64)
    # Chain attributed at observation creation, before origin
    # grouping, so grouping/judging never see an unattributed item.
    chain_id: Optional[str] = Field(default=None, min_length=1, max_length=200)
    chain_status: ChainStatus = ChainStatus.UNKNOWN
    chain_method: str = Field(default=CHAIN_POLICY_METHOD, min_length=1, max_length=80)
    chain_version: str = Field(default=CHAIN_POLICY_VERSION, min_length=1, max_length=20)

    @property
    def evidence_ref(self) -> str:
        return f"news-observation:{self.content_hash}"


class PropagationRecord(BaseModel):
    """One outlet carrying a text whose origin is another observation."""

    model_config = ConfigDict(frozen=True, extra="forbid")
    origin_id: str = Field(min_length=1, max_length=80)
    source_id: str = Field(min_length=1, max_length=200)
    content_hash: str = Field(min_length=64, max_length=64)
    observed_at: datetime


class OriginGroup(BaseModel):
    """One origin text plus every propagation of it seen so far."""

    model_config = ConfigDict(frozen=True, extra="forbid")
    origin_id: str = Field(min_length=1, max_length=80)
    representative_hash: str = Field(min_length=64, max_length=64)
    propagations: tuple[PropagationRecord, ...] = ()

    @property
    def outlet_count(self) -> int:
        return 1 + len(self.propagations)

    @property
    def independent_origin_count(self) -> int:
        """Corroboration counts origins: a republication adds zero."""
        return 1


class ResidueRecord(BaseModel):
    """Observation the deterministic extractor could not resolve.

    Residue is registered, never guessed: it is the input queue of the
    LLM extractor of slice 6.
    """

    model_config = ConfigDict(frozen=True, extra="forbid")
    content_hash: str = Field(min_length=64, max_length=64)
    topic_id: str = Field(min_length=1, max_length=80)
    reason: str = Field(min_length=1, max_length=200)


class IngestionResult(BaseModel):
    model_config = ConfigDict(frozen=True, extra="forbid")
    observations: tuple[RawNewsObservation, ...] = ()
    duplicates: int = 0
    new_sources: tuple[SourceRecord, ...] = ()
    # Every source created OR updated in the batch (items_seen etc.),
    # so persistence upserts counters, not only creations (finding G).
    touched_sources: tuple[SourceRecord, ...] = ()
    assertions: tuple[Assertion, ...] = ()
    propagations: tuple[PropagationRecord, ...] = ()
    residue: tuple[ResidueRecord, ...] = ()


# ---------------------------------------------------------------------------
# Normalization helpers (deterministic, no locale dependence).
# ---------------------------------------------------------------------------


def _fold(text: str) -> str:
    """Case/accent-folded text for matching; originals are preserved."""
    decomposed = unicodedata.normalize("NFKD", text.casefold())
    return "".join(ch for ch in decomposed if not unicodedata.combining(ch))


def _slug(text: str) -> str:
    folded = _fold(text)
    slug = re.sub(r"[^a-z0-9]+", "-", folded).strip("-")
    return slug[:80] or "unknown"


def _content_hash(title: str, source_name: str, url: str) -> str:
    canonical = "\n".join([_fold(title).strip(), _fold(source_name).strip(), url.strip()])
    return hashlib.sha256(canonical.encode("utf-8")).hexdigest()


def _title_fingerprint(title: str) -> str:
    return re.sub(r"[^a-z0-9]+", " ", _fold(title)).strip()


def _shingles(title: str, size: int = 3) -> frozenset[str]:
    tokens = _title_fingerprint(title).split()
    if len(tokens) < size:
        return frozenset(tokens)
    return frozenset(" ".join(tokens[i : i + size]) for i in range(len(tokens) - size + 1))


def title_similarity(a: str, b: str) -> float:
    """Jaccard similarity over word shingles; 1.0 for identical titles."""
    # Short titles (<3 tokens): token-set equality is not evidence of
    # same origin (finding F); only identical folded titles match.
    if len(_title_fingerprint(a).split()) < 3 or len(
        _title_fingerprint(b).split()
    ) < 3:
        return 1.0 if _title_fingerprint(a) == _title_fingerprint(b) else 0.0
    sa, sb = _shingles(a), _shingles(b)
    if not sa or not sb:
        return 0.0
    return len(sa & sb) / len(sa | sb)


# ---------------------------------------------------------------------------
# Dynamic source registration (B1): class from domain signals only.
# ---------------------------------------------------------------------------

_SOCIAL_DOMAINS = frozenset(
    {
        "x.com",
        "twitter.com",
        "facebook.com",
        "instagram.com",
        "youtube.com",
        "tiktok.com",
        "threads.net",
        "bsky.app",
    }
)
_AGGREGATOR_DOMAINS = frozenset({"news.google.com", "flipboard.com", "msn.com"})
_OFFICIAL_SUFFIXES = (".gov", ".gov.br", ".mil", ".mil.br", ".jus.br", ".leg.br")


def infer_source_class(domain: str) -> SourceClass:
    """Deterministic class signals; everything else is honestly unknown.

    Established-media status is never inferred from a domain shape: a
    vehicle earns trust by history (slice 5), not by looking like one.
    """
    normalized = domain.strip().lower().removeprefix("www.")
    if normalized in _SOCIAL_DOMAINS or any(
        normalized.endswith("." + d) for d in _SOCIAL_DOMAINS
    ):
        return SourceClass.SOCIAL
    if normalized in _AGGREGATOR_DOMAINS:
        return SourceClass.AGGREGATOR
    if normalized.endswith(_OFFICIAL_SUFFIXES) or normalized in {
        suffix.lstrip(".") for suffix in _OFFICIAL_SUFFIXES
    }:
        return SourceClass.OFFICIAL
    return SourceClass.UNKNOWN


def publisher_domain_for(url: str, source_name: str) -> str:
    """Publisher domain for an item.

    Google News RSS links point at the aggregator redirect, not at the
    publisher; in that case the publisher identity is the source name
    the feed itself declares, turned into a stable pseudo-domain so
    each vehicle registers separately instead of collapsing into the
    aggregator.
    """
    host = (urlsplit(url).hostname or "").lower().removeprefix("www.")
    if host and host not in _AGGREGATOR_DOMAINS:
        return host
    if source_name.strip():
        return f"{_slug(source_name)}.publisher"
    return host or "unknown.publisher"


# ---------------------------------------------------------------------------
# Gazetteer v1: small, versioned, extensible. No invented coverage: an
# entity outside this table is residue, not a guess.
# ---------------------------------------------------------------------------


class GazetteerEntity(BaseModel):
    model_config = ConfigDict(frozen=True, extra="forbid")
    entity_id: str
    kind: str  # country | city | company | index | commodity | currency | place
    aliases: tuple[str, ...]


GAZETTEER: tuple[GazetteerEntity, ...] = (
    GazetteerEntity(entity_id="country:brasil", kind="country", aliases=("brasil",)),
    GazetteerEntity(
        entity_id="country:estados-unidos",
        kind="country",
        aliases=("estados unidos", "eua"),
    ),
    GazetteerEntity(entity_id="country:ucrania", kind="country", aliases=("ucrania",)),
    GazetteerEntity(entity_id="country:russia", kind="country", aliases=("russia",)),
    GazetteerEntity(entity_id="country:china", kind="country", aliases=("china",)),
    GazetteerEntity(entity_id="country:israel", kind="country", aliases=("israel",)),
    GazetteerEntity(entity_id="place:gaza", kind="place", aliases=("gaza",)),
    GazetteerEntity(
        entity_id="city:florianopolis", kind="city", aliases=("florianopolis",)
    ),
    GazetteerEntity(entity_id="city:sao-paulo", kind="city", aliases=("sao paulo",)),
    GazetteerEntity(entity_id="city:biguacu", kind="city", aliases=("biguacu",)),
    GazetteerEntity(entity_id="index:ibovespa", kind="index", aliases=("ibovespa",)),
    GazetteerEntity(entity_id="currency:dolar", kind="currency", aliases=("dolar",)),
    GazetteerEntity(entity_id="currency:euro", kind="currency", aliases=("euro",)),
    GazetteerEntity(
        entity_id="commodity:petroleo", kind="commodity", aliases=("petroleo",)
    ),
    GazetteerEntity(entity_id="commodity:ouro", kind="commodity", aliases=("ouro",)),
    GazetteerEntity(entity_id="commodity:soja", kind="commodity", aliases=("soja",)),
    GazetteerEntity(entity_id="commodity:milho", kind="commodity", aliases=("milho",)),
    GazetteerEntity(
        entity_id="company:petrobras", kind="company", aliases=("petrobras",)
    ),
    GazetteerEntity(
        entity_id="company:vale", kind="company", aliases=("vale s.a", "mineradora vale")
    ),
)

_ALIAS_PATTERNS: tuple[tuple[GazetteerEntity, re.Pattern[str]], ...] = tuple(
    (
        entity,
        re.compile(r"\b(?:" + "|".join(re.escape(a) for a in entity.aliases) + r")\b"),
    )
    for entity in GAZETTEER
)


def find_entities(title: str) -> tuple[GazetteerEntity, ...]:
    folded = _fold(title)
    return tuple(entity for entity, pattern in _ALIAS_PATTERNS if pattern.search(folded))


# ---------------------------------------------------------------------------
# Deterministic extraction: numbers, units, unambiguous predicates only.
# ---------------------------------------------------------------------------

_NUMBER = r"\d{1,3}(?:\.\d{3})+(?:,\d+)?|\d+(?:,\d+)?"
_PERCENT_RE = re.compile(rf"({_NUMBER})\s*%")
_BRL_RE = re.compile(rf"R\$\s*({_NUMBER})")
_USD_RE = re.compile(rf"(?:US\$|USD)\s*({_NUMBER})")
_POINTS_RE = re.compile(rf"({_NUMBER})\s*pontos\b")
_MAGNITUDE_RE = re.compile(rf"magnitude\s*(?:de\s*)?({_NUMBER})")
_UP_WORDS = ("alta", "sobe", "subiu", "avanca", "avancou", "dispara", "disparou")
_DOWN_WORDS = ("queda", "cai", "caiu", "recua", "recuou", "despenca", "despencou")
_EVENT_WORDS = {
    "ataque aereo": "ataque_aereo",
    "bombardeio": "bombardeio",
    "invasao": "invasao",
    "explosao": "explosao",
    "terremoto": "terremoto",
    "enchente": "enchente",
    "tempestade": "tempestade",
}
_ALERT_RE = re.compile(r"alerta\s+(vermelho|laranja|amarelo)")


def parse_pt_number(raw: str) -> float:
    """PT-BR number: '.' groups thousands, ',' is the decimal mark."""
    return float(raw.replace(".", "").replace(",", "."))


class _Extraction(BaseModel):
    model_config = ConfigDict(frozen=True, extra="forbid")
    entity_id: str
    predicate: str
    value: AssertionValue
    completeness: float


def extract_assertions(title: str) -> tuple[tuple[_Extraction, ...], Optional[str]]:
    """Extract (extractions, residue_reason) from one headline.

    A predicate is emitted only when entity + pattern + direction are
    unambiguous. Anything else returns a residue reason for slice 6.
    """
    folded = _fold(title)
    entities = find_entities(title)
    if not entities:
        return (), "no_gazetteer_entity"
    extractions: list[_Extraction] = []

    percent = _PERCENT_RE.search(folded)
    if percent:
        up = any(re.search(rf"\b{w}\b", folded) for w in _UP_WORDS)
        down = any(re.search(rf"\b{w}\b", folded) for w in _DOWN_WORDS)
        if up != down:
            sign = 1.0 if up else -1.0
            candidates = [
                e
                for e in entities
                if e.kind in {"index", "currency", "commodity", "company"}
            ]
            if len(candidates) == 1:
                for entity in candidates:
                    extractions.append(
                        _Extraction(
                            entity_id=entity.entity_id,
                            predicate="percent_change",
                            value=AssertionValue(
                                number=sign * parse_pt_number(percent.group(1)),
                                unit="%",
                            ),
                            completeness=1.0,
                        )
                    )
    points = _POINTS_RE.search(folded)
    if points:
        for entity in [e for e in entities if e.kind == "index"][:1]:
            extractions.append(
                    _Extraction(
                        entity_id=entity.entity_id,
                        predicate="index_level",
                        value=AssertionValue(
                            number=parse_pt_number(points.group(1)), unit="pontos"
                        ),
                        completeness=1.0,
                    )
            )
    for pattern, unit in ((_BRL_RE, "BRL"), (_USD_RE, "USD")):
        money = pattern.search(title) or pattern.search(folded)
        if money:
            candidates = [e for e in entities if e.kind in {"currency", "commodity"}]
            if len(candidates) == 1:
                for entity in candidates:
                    extractions.append(
                        _Extraction(
                            entity_id=entity.entity_id,
                            predicate="price",
                            value=AssertionValue(
                                number=parse_pt_number(money.group(1)), unit=unit
                            ),
                            completeness=1.0,
                        )
                    )
    magnitude = _MAGNITUDE_RE.search(folded)
    if magnitude:
        places = [e for e in entities if e.kind in {"country", "city", "place"}]
        if len(places) == 1:
            for entity in places:
                extractions.append(
                    _Extraction(
                        entity_id=entity.entity_id,
                        predicate="magnitude",
                        value=AssertionValue(
                            number=parse_pt_number(magnitude.group(1)),
                            unit="magnitude",
                        ),
                        completeness=1.0,
                    )
                )
    alert = _ALERT_RE.search(folded)
    if alert:
        places = [e for e in entities if e.kind in {"country", "city", "place"}]
        if len(places) == 1:
            for entity in places:
                extractions.append(
                    _Extraction(
                        entity_id=entity.entity_id,
                        predicate="alert_level",
                        value=AssertionValue(text=alert.group(1)),
                        completeness=1.0,
                    )
                )
    if not extractions:
        for phrase, canonical in _EVENT_WORDS.items():
            if re.search(rf"\b{re.escape(phrase)}\b", folded):
                places = [
                    e for e in entities if e.kind in {"country", "city", "place"}
                ]
                if len(places) == 1:
                    for entity in places:
                        extractions.append(
                            _Extraction(
                                entity_id=entity.entity_id,
                                predicate="event_occurred",
                                value=AssertionValue(text=canonical),
                                completeness=0.8,
                            )
                        )
                break
    if not extractions:
        return (), "no_unambiguous_predicate"
    return tuple(extractions), None


def _confidence_profile(
    source: SourceRecord, completeness: float
) -> ObservationConfidenceProfile:
    """Producer profile: reliability + completeness only.

    Identity and assertion stay null at production (approved design
    27/12/2026): a gazetteer name match is a candidate, not an
    official namespace match, and corroboration does not exist yet.
    The deterministic judge computes assertion confidence later.
    """
    return ObservationConfidenceProfile(
        source_reliability=source_class_reliability(source.source_class),
        observation_confidence=ConfidenceDimension(
            value=completeness,
            method=COMPLETENESS_METHOD,
            version=COMPLETENESS_VERSION,
        ),
        identity_match_confidence=None,
        assertion_confidence=None,
    )


# ---------------------------------------------------------------------------
# Ingestor: in-memory state, idempotent replay, origin grouping.
# ---------------------------------------------------------------------------


class NewsFactIngestor:
    """Stateful ingestion over the desktop news flow.

    State is process memory by design in this slice: sources,
    observations, origins and assertions are rebuilt deterministically
    by replaying the flow (every id derives from content hashes).
    Persistence is slice 3, behind the owner's DDL gate. Nothing here
    activates production or changes flags.
    """

    def __init__(
        self,
        scope_id: str = "global:public-news",
        chain_policy: SourceChainPolicy = EMPTY_CHAIN_POLICY,
    ) -> None:
        if not scope_id.strip():
            raise ValueError("scope_id is required")
        self.scope_id = scope_id
        self.chain_policy = chain_policy
        self._sources: dict[str, SourceRecord] = {}
        self._observations: dict[str, RawNewsObservation] = {}
        self._origins: dict[str, OriginGroup] = {}
        self._origin_by_hash: dict[str, str] = {}
        self._assertions: dict[str, Assertion] = {}
        self._residue: dict[str, ResidueRecord] = {}

    # -- read views ---------------------------------------------------------
    @property
    def sources(self) -> tuple[SourceRecord, ...]:
        return tuple(self._sources[k] for k in sorted(self._sources))

    @property
    def observations(self) -> tuple[RawNewsObservation, ...]:
        return tuple(self._observations[k] for k in sorted(self._observations))

    @property
    def origins(self) -> tuple[OriginGroup, ...]:
        return tuple(self._origins[k] for k in sorted(self._origins))

    @property
    def assertions(self) -> tuple[Assertion, ...]:
        return tuple(self._assertions[k] for k in sorted(self._assertions))

    @property
    def residue(self) -> tuple[ResidueRecord, ...]:
        return tuple(self._residue[k] for k in sorted(self._residue))

    def independent_origin_count(self, entity_id: str, predicate: str) -> int:
        """Sustaining origins asserting (entity, predicate).

        Finding C: quarantined sources are weak evidence and never
        enter the corroboration quorum; only origins whose asserting
        source can_sustain count. Republications add 0.
        """
        origins = set()
        for a in self._assertions.values():
            if a.entity_id != entity_id or a.predicate != predicate:
                continue
            source = self._sources.get(a.source_id)
            if source is None or not source.can_sustain:
                continue
            h = a.evidence_ref.removeprefix("news-observation:")
            if h in self._origin_by_hash:
                origins.add(self._origin_by_hash[h])
        return len(origins)

    # -- ingestion ----------------------------------------------------------
    def ingest_briefing(
        self, briefing: Mapping[str, Any], *, observed_at: Optional[datetime] = None
    ) -> IngestionResult:
        """Ingest one ``build_briefing`` payload (topics -> items)."""
        items: list[tuple[str, Mapping[str, Any]]] = []
        for topic in briefing.get("topics", []) or []:
            if not isinstance(topic, Mapping):
                continue
            topic_id = str(topic.get("id") or "unknown")
            for item in topic.get("items", []) or []:
                if isinstance(item, Mapping):
                    items.append((topic_id, item))
        return self.ingest_items(items, observed_at=observed_at)

    def ingest_items(
        self,
        items: Iterable[tuple[str, Mapping[str, Any]]],
        *,
        observed_at: Optional[datetime] = None,
    ) -> IngestionResult:
        now = observed_at or datetime.now(timezone.utc)
        new_observations: list[RawNewsObservation] = []
        new_sources: list[SourceRecord] = []
        touched: dict[str, SourceRecord] = {}
        new_assertions: list[Assertion] = []
        new_propagations: list[PropagationRecord] = []
        new_residue: list[ResidueRecord] = []
        duplicates = 0

        ordered = sorted(
            items,
            key=lambda pair: (
                str(pair[1].get("published_at") or ""),
                str(pair[1].get("source") or ""),
                str(pair[1].get("title") or ""),
                str(pair[1].get("url") or pair[1].get("link") or ""),
            ),
        )
        for topic_id, item in ordered:
            observation = self._observation(topic_id, item, now)
            if observation is None:
                continue
            if observation.content_hash in self._observations:
                duplicates += 1
                continue
            source, created = self._register_source(observation, now)
            touched[source.source_id] = source
            if created:
                new_sources.append(source)
            self._observations[observation.content_hash] = observation
            new_observations.append(observation)

            origin, propagation = self._assign_origin(observation, now)
            if propagation is not None:
                new_propagations.append(propagation)
                # Same origin text: the representative already produced
                # its assertions/residue. A republication corroborates
                # nothing and extracts nothing new.
                continue

            extractions, reason = extract_assertions(observation.title)
            if reason is not None:
                record = ResidueRecord(
                    content_hash=observation.content_hash,
                    topic_id=topic_id,
                    reason=reason,
                )
                self._residue[observation.content_hash] = record
                new_residue.append(record)
                continue
            for extraction in extractions:
                assertion = self._assertion(observation, source, extraction)
                if assertion.assertion_id not in self._assertions:
                    self._assertions[assertion.assertion_id] = assertion
                    new_assertions.append(assertion)

        return IngestionResult(
            observations=tuple(new_observations),
            duplicates=duplicates,
            new_sources=tuple(new_sources),
            touched_sources=tuple(touched[k] for k in sorted(touched)),
            assertions=tuple(new_assertions),
            propagations=tuple(new_propagations),
            residue=tuple(new_residue),
        )

    # -- internals ------------------------------------------------------------
    def _observation(
        self, topic_id: str, item: Mapping[str, Any], now: datetime
    ) -> Optional[RawNewsObservation]:
        title = str(item.get("title") or "").strip()
        url = str(item.get("url") or item.get("link") or "").strip()
        if not title or not url:
            return None
        parts = urlsplit(url)
        if parts.scheme not in {"http", "https"} or not parts.netloc:
            return None
        if parts.username or parts.password:
            return None
        source_name = str(item.get("source") or "").strip()
        domain = publisher_domain_for(url, source_name)
        published_at = _parse_datetime(item.get("published_at"))
        chain = self.chain_policy.assign(domain)
        return RawNewsObservation(
            scope_id=self.scope_id,
            topic_id=topic_id[:80],
            title=title[:500],
            source_name=source_name[:200],
            url=url[:1000],
            publisher_domain=domain,
            source_id=source_id_for_domain(domain),
            published_at=published_at,
            observed_at=now,
            content_hash=_content_hash(title, source_name, url),
            chain_id=chain.chain_id,
            chain_status=chain.chain_status,
            chain_method=chain.chain_method,
            chain_version=chain.chain_version,
        )

    def _register_source(
        self, observation: RawNewsObservation, now: datetime
    ) -> tuple[SourceRecord, bool]:
        existing = self._sources.get(observation.source_id)
        if existing is not None:
            update: dict[str, Any] = {
                "last_seen_at": max(existing.last_seen_at, now),
                "items_seen": existing.items_seen + 1,
            }
            # Curated evidence may arrive after first sight: a newly
            # declared chain upgrades the record. The reverse never
            # happens silently -- an empty/unknown policy does not
            # erase a declared chain already on record.
            if observation.chain_status is ChainStatus.DECLARED:
                update.update(
                    chain_id=observation.chain_id,
                    chain_status=observation.chain_status,
                    chain_method=observation.chain_method,
                    chain_version=observation.chain_version,
                )
            updated = existing.model_copy(update=update)
            self._sources[observation.source_id] = updated
            return updated, False
        record = SourceRecord(
            source_id=observation.source_id,
            domain=observation.publisher_domain,
            display_name=observation.source_name or None,
            source_class=infer_source_class(observation.publisher_domain),
            first_seen_at=now,
            last_seen_at=now,
            items_seen=1,
            quarantined=True,
            chain_id=observation.chain_id,
            chain_status=observation.chain_status,
            chain_method=observation.chain_method,
            chain_version=observation.chain_version,
        )
        self._sources[record.source_id] = record
        return record, True

    def _assign_origin(
        self, observation: RawNewsObservation, now: datetime
    ) -> tuple[OriginGroup, Optional[PropagationRecord]]:
        for origin in [self._origins[k] for k in sorted(self._origins)]:
            representative = self._observations[origin.representative_hash]
            if (
                title_similarity(observation.title, representative.title)
                >= SAME_ORIGIN_SIMILARITY_THRESHOLD
            ):
                propagation = PropagationRecord(
                    origin_id=origin.origin_id,
                    source_id=observation.source_id,
                    content_hash=observation.content_hash,
                    observed_at=now,
                )
                updated = origin.model_copy(
                    update={"propagations": origin.propagations + (propagation,)}
                )
                self._origins[origin.origin_id] = updated
                self._origin_by_hash[observation.content_hash] = origin.origin_id
                return updated, propagation
        origin_id = "origin:" + hashlib.sha256(
            _title_fingerprint(observation.title).encode("utf-8")
        ).hexdigest()[:24]
        origin = OriginGroup(
            origin_id=origin_id, representative_hash=observation.content_hash
        )
        self._origins[origin_id] = origin
        self._origin_by_hash[observation.content_hash] = origin_id
        return origin, None

    def _assertion(
        self,
        observation: RawNewsObservation,
        source: SourceRecord,
        extraction: _Extraction,
    ) -> Assertion:
        valid_from = observation.published_at or observation.observed_at
        return Assertion(
            scope_id=self.scope_id,
            entity_id=extraction.entity_id,
            predicate=extraction.predicate,
            value=extraction.value,
            valid_from=valid_from,
            observed_at=observation.observed_at,
            source_id=source.source_id,
            evidence_ref=observation.evidence_ref,
            confidence=_confidence_profile(source, extraction.completeness),
            projector_id=INGESTOR_ID,
            projector_version=INGESTOR_VERSION,
            idempotency_key=(
                f"{observation.content_hash}:{extraction.entity_id}:"
                f"{extraction.predicate}"
            ),
        )


def _parse_datetime(value: Any) -> Optional[datetime]:
    if isinstance(value, datetime):
        return value if value.tzinfo else value.replace(tzinfo=timezone.utc)
    if isinstance(value, str) and value.strip():
        try:
            parsed = datetime.fromisoformat(value.replace("Z", "+00:00"))
        except ValueError:
            return None
        return parsed if parsed.tzinfo else parsed.replace(tzinfo=timezone.utc)
    return None
