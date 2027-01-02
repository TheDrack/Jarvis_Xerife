"""Supabase persistence for fact links (WM-FACT-LINKS-01 slice 3).

Stores the slice 1 contracts (assertions, change events, relations,
link evaluations, dynamically registered sources) in the tables created
by ``supabase/migrations/20261226193000_fact_links_persistence.sql``.
Append-only tables are written with insert-or-ignore on their scoped
idempotency claim, so replaying the same ingestion/projector output
inserts nothing; record ids are the deterministic UUIDv5 ids from the
domain, so reconstruction from the tables reproduces the same state.

Behind a flag that defaults OFF
(``JARVIS_FACT_LINKS_PERSISTENCE_ENABLED``): slice 3 proves the schema
and this adapter in a disposable PostgreSQL/PostgREST only. Applying
the migration in production and flipping the flag are separate owner
gates; nothing here activates production.

Sensitive identity (WM-FACT-LINKS-IDENTITY-HMAC-WIRING-01): every
write path runs the fail-closed identity gate from
``app.application.services.fact_links_identity`` before any row is
sent. Sensitive identifiers persist only as HMAC canonical keys with
an explicit key version; missing key material denies the batch and
nothing is written. ``verify_hmac_rotation`` proves old-key
retirement against the stored canonical keys before it is allowed.
"""

from __future__ import annotations

import os
from datetime import datetime, timezone
from typing import Any, Iterable, Optional

from app.application.services.fact_links_identity import (
    DEFAULT_IDENTITY_POLICY,
    HmacKeyMaterial,
    IdentityPolicy,
    canonicalize_assertion_identity,
    canonicalize_evaluation_identity,
    canonicalize_reference,
    canonicalize_relation_identity,
    parse_canonical_identity_key,
    prove_rotation_retirement,
)
from app.domain.intelligence.contracts import ObservationConfidenceProfile
from app.domain.intelligence.fact_links import (
    Assertion,
    AssertionValue,
    ChainStatus,
    ChangeEvent,
    HmacRotationProof,
    LinkEvaluation,
    ProjectionResult,
    Relation,
    SourceClass,
    SourceRecord,
    project_assertions,
)

FACT_LINKS_PERSISTENCE_ENV = "JARVIS_FACT_LINKS_PERSISTENCE_ENABLED"
_TRUTHY = {"1", "true", "yes", "on"}

SOURCES_TABLE = "world_sources"
ASSERTIONS_TABLE = "world_assertions"
CHANGE_EVENTS_TABLE = "world_change_events"
RELATIONS_TABLE = "world_relations"
LINK_EVALUATIONS_TABLE = "world_link_evaluations"


def fact_links_persistence_enabled(env: Optional[dict[str, str]] = None) -> bool:
    """Flag check; defaults off, production activation is a later gate."""
    source = os.environ if env is None else env
    return source.get(FACT_LINKS_PERSISTENCE_ENV, "false").strip().lower() in _TRUTHY


def _iso(value: Optional[datetime]) -> Optional[str]:
    return value.astimezone(timezone.utc).isoformat() if value is not None else None


def _parse_timestamp(value: Any) -> datetime:
    parsed = datetime.fromisoformat(str(value).replace("Z", "+00:00"))
    if parsed.tzinfo is None:
        parsed = parsed.replace(tzinfo=timezone.utc)
    return parsed


def _confidence_payload(
    profile: Optional[ObservationConfidenceProfile],
) -> Optional[dict[str, Any]]:
    return profile.model_dump(mode="json") if profile is not None else None


def _confidence_from_row(row: dict[str, Any]) -> Optional[ObservationConfidenceProfile]:
    raw = row.get("confidence")
    return ObservationConfidenceProfile.model_validate(raw) if raw else None


class SupabaseFactLinksStore:
    """Insert-or-ignore writer plus scoped readers for reconstruction."""

    def __init__(
        self,
        client: Any,
        *,
        identity_policy: IdentityPolicy = DEFAULT_IDENTITY_POLICY,
        hmac_key_material: Optional[HmacKeyMaterial] = None,
    ) -> None:
        self._client = client
        self._identity_policy = identity_policy
        # Key material is held in memory only; never logged/returned.
        # Absent material does not block non-sensitive persistence,
        # but any sensitive identifier in a batch denies the batch.
        self._hmac_key_material = hmac_key_material

    @classmethod
    def from_env_if_enabled(cls, client: Any) -> Optional["SupabaseFactLinksStore"]:
        """Return a store only when the flag is on; otherwise None.

        HMAC key material is loaded from the environment by name
        (key + explicit version); when absent the store still serves
        non-sensitive references and denies sensitive ones closed.
        """
        if not fact_links_persistence_enabled():
            return None
        return cls(client, hmac_key_material=HmacKeyMaterial.from_env())

    # -- writes ---------------------------------------------------------
    def _insert_ignore(
        self, table: str, rows: list[dict[str, Any]], on_conflict: str
    ) -> int:
        if not rows:
            return 0
        response = (
            self._client.table(table)
            .upsert(rows, on_conflict=on_conflict, ignore_duplicates=True)
            .execute()
        )
        return len(getattr(response, "data", None) or [])

    def upsert_sources(self, sources: Iterable[SourceRecord]) -> int:
        """Register/refresh dynamic sources (the one mutable table)."""
        rows = [
            {
                "source_id": s.source_id,
                "domain": s.domain,
                "display_name": s.display_name,
                "source_class": s.source_class.value,
                "quarantined": s.quarantined,
                "first_seen_at": _iso(s.first_seen_at),
                "last_seen_at": _iso(s.last_seen_at),
                "items_seen": s.items_seen,
                "corroborations": s.corroborations,
                "contradictions": s.contradictions,
                "chain_id": s.chain_id,
                "chain_status": s.chain_status.value,
                "chain_method": s.chain_method,
                "chain_version": s.chain_version,
            }
            for s in sources
        ]
        if not rows:
            return 0
        response = (
            self._client.table(SOURCES_TABLE)
            .upsert(rows, on_conflict="source_id")
            .execute()
        )
        return len(getattr(response, "data", None) or [])

    def insert_assertions(self, assertions: Iterable[Assertion]) -> int:
        # Identity gate first: a denied batch sends no rows at all.
        gated = tuple(
            canonicalize_assertion_identity(
                a,
                policy=self._identity_policy,
                key_material=self._hmac_key_material,
            )
            for a in assertions
        )
        rows = [
            {
                "assertion_id": a.assertion_id,
                "scope_id": a.scope_id,
                "entity_id": a.entity_id,
                "predicate": a.predicate,
                "predicate_vocabulary_version": a.predicate_vocabulary_version,
                "value": a.value.model_dump(mode="json"),
                "valid_from": _iso(a.valid_from),
                "valid_to": _iso(a.valid_to),
                "observed_at": _iso(a.observed_at),
                "source_id": a.source_id,
                "evidence_ref": a.evidence_ref,
                "confidence": _confidence_payload(a.confidence),
                "projector_id": a.projector_id,
                "projector_version": a.projector_version,
                "idempotency_key": a.idempotency_key,
            }
            for a in gated
        ]
        return self._insert_ignore(
            ASSERTIONS_TABLE, rows, "scope_id,idempotency_key"
        )

    def insert_change_events(self, events: Iterable[ChangeEvent]) -> int:
        # Same identity gate: a change event about a sensitive entity
        # carries the canonical key, never the plaintext identifier.
        gated = tuple(
            e.model_copy(
                update={
                    "entity_id": canonicalize_reference(
                        e.entity_id,
                        scope_id=e.scope_id,
                        policy=self._identity_policy,
                        key_material=self._hmac_key_material,
                        max_length=200,
                    )[0]
                }
            )
            for e in events
        )
        rows = [
            {
                "change_event_id": e.change_event_id,
                "scope_id": e.scope_id,
                "entity_id": e.entity_id,
                "predicate": e.predicate,
                "before_assertion_id": e.before_assertion_id,
                "after_assertion_id": e.after_assertion_id,
                "delta_number": e.delta_number,
                "changed_at": _iso(e.changed_at),
                "rule_version": e.rule_version,
            }
            for e in gated
        ]
        return self._insert_ignore(CHANGE_EVENTS_TABLE, rows, "change_event_id")

    def insert_relations(self, relations: Iterable[Relation]) -> int:
        gated = tuple(
            canonicalize_relation_identity(
                r,
                policy=self._identity_policy,
                key_material=self._hmac_key_material,
            )
            for r in relations
        )
        rows = [
            {
                "relation_id": r.relation_id,
                "scope_id": r.scope_id,
                "subject_ref": r.subject_ref,
                "relation_type": r.relation_type.value,
                "object_ref": r.object_ref,
                "strength": r.strength,
                "method": r.method,
                "method_version": r.method_version,
                "evidence_refs": list(r.evidence_refs),
                "window_start": _iso(r.window_start),
                "window_end": _iso(r.window_end),
                "confidence": _confidence_payload(r.confidence),
                "status": r.status.value,
                "idempotency_key": r.idempotency_key,
            }
            for r in gated
        ]
        return self._insert_ignore(RELATIONS_TABLE, rows, "scope_id,idempotency_key")

    def insert_link_evaluations(
        self, evaluations: Iterable[LinkEvaluation]
    ) -> int:
        gated = tuple(
            canonicalize_evaluation_identity(
                e,
                policy=self._identity_policy,
                key_material=self._hmac_key_material,
            )
            for e in evaluations
        )
        rows = [
            {
                "evaluation_id": e.evaluation_id,
                "scope_id": e.scope_id,
                "subject_refs": list(e.subject_refs),
                "window_start": _iso(e.window_start),
                "window_end": _iso(e.window_end),
                "sources_checked": list(e.sources_checked),
                "coverage": e.coverage,
                "method": e.method,
                "method_version": e.method_version,
                "result": e.result.value,
                "evaluated_at": _iso(e.evaluated_at),
                "idempotency_key": e.idempotency_key,
            }
            for e in gated
        ]
        return self._insert_ignore(
            LINK_EVALUATIONS_TABLE, rows, "scope_id,idempotency_key"
        )

    def persist_ingestion(
        self,
        *,
        sources: Iterable[SourceRecord],
        assertions: Iterable[Assertion],
        scope_id: str,
        now: datetime,
        relations: Iterable[Relation] = (),
        evaluations: Iterable[LinkEvaluation] = (),
    ) -> dict[str, int]:
        """Persist one ingestion batch plus its derived change events.

        Sources first (assertions reference them), then assertions, then
        the projector's change events over the batch, then relations and
        evaluations. Every write is insert-or-ignore, so replaying the
        same batch returns zero new append-only rows.
        """
        source_list = tuple(sources)
        # Identity gate over the whole batch BEFORE any write, so a
        # denied sensitive identifier leaves every table untouched
        # (sources included), never a partial batch.
        assertion_list = tuple(
            canonicalize_assertion_identity(
                a,
                policy=self._identity_policy,
                key_material=self._hmac_key_material,
            )
            for a in assertions
        )
        relation_list = tuple(
            canonicalize_relation_identity(
                r,
                policy=self._identity_policy,
                key_material=self._hmac_key_material,
            )
            for r in relations
        )
        evaluation_list = tuple(
            canonicalize_evaluation_identity(
                e,
                policy=self._identity_policy,
                key_material=self._hmac_key_material,
            )
            for e in evaluations
        )
        # Finding A: sustaining uses the COMPLETE known source set
        # (batch union stored), and the projection runs over all
        # stored assertions after insert, so persisted state equals
        # rebuild_projection instead of diverging on partial batches.
        stored_sources = {s.source_id: s for s in self.load_sources()}
        for s in source_list:
            stored_sources[s.source_id] = s
        sustaining = frozenset(
            s.source_id for s in stored_sources.values() if s.can_sustain
        )
        counts_sources = self.upsert_sources(source_list)
        counts_assertions = self.insert_assertions(assertion_list)
        projection = project_assertions(
            self.load_assertions(scope_id),
            scope_id=scope_id,
            now=now,
            sustaining_source_ids=sustaining,
        )
        return {
            "sources": counts_sources,
            "assertions": counts_assertions,
            "change_events": self.insert_change_events(projection.change_events),
            "relations": self.insert_relations(relation_list),
            "link_evaluations": self.insert_link_evaluations(evaluation_list),
        }

    # -- reads / reconstruction -----------------------------------------
    def _select(self, table: str, scope_id: Optional[str] = None) -> list[dict[str, Any]]:
        query = self._client.table(table).select("*")
        if scope_id is not None:
            query = query.eq("scope_id", scope_id)
        response = query.execute()
        return list(getattr(response, "data", None) or [])

    def load_sources(self) -> tuple[SourceRecord, ...]:
        return tuple(
            SourceRecord(
                source_id=row["source_id"],
                domain=row["domain"],
                display_name=row.get("display_name"),
                source_class=SourceClass(row["source_class"]),
                first_seen_at=_parse_timestamp(row["first_seen_at"]),
                last_seen_at=_parse_timestamp(row["last_seen_at"]),
                items_seen=int(row.get("items_seen") or 0),
                corroborations=int(row.get("corroborations") or 0),
                contradictions=int(row.get("contradictions") or 0),
                quarantined=bool(row["quarantined"]),
                chain_id=row.get("chain_id"),
                chain_status=ChainStatus(row.get("chain_status") or "unknown"),
                chain_method=row.get("chain_method"),
                chain_version=row.get("chain_version"),
            )
            for row in self._select(SOURCES_TABLE)
        )

    def load_assertions(self, scope_id: str) -> tuple[Assertion, ...]:
        return tuple(
            Assertion(
                scope_id=row["scope_id"],
                entity_id=row["entity_id"],
                predicate=row["predicate"],
                predicate_vocabulary_version=row["predicate_vocabulary_version"],
                value=AssertionValue.model_validate(row["value"]),
                valid_from=_parse_timestamp(row["valid_from"]),
                valid_to=(
                    _parse_timestamp(row["valid_to"]) if row.get("valid_to") else None
                ),
                observed_at=_parse_timestamp(row["observed_at"]),
                source_id=row["source_id"],
                evidence_ref=row["evidence_ref"],
                confidence=_confidence_from_row(row),
                projector_id=row["projector_id"],
                projector_version=row["projector_version"],
                idempotency_key=row["idempotency_key"],
            )
            for row in self._select(ASSERTIONS_TABLE, scope_id)
        )

    def rebuild_projection(self, scope_id: str, *, now: datetime) -> ProjectionResult:
        """Reconstruct current state + change events from stored rows."""
        sources = self.load_sources()
        sustaining = frozenset(s.source_id for s in sources if s.can_sustain)
        return project_assertions(
            self.load_assertions(scope_id),
            scope_id=scope_id,
            now=now,
            sustaining_source_ids=sustaining,
        )


    # -- HMAC rotation proof --------------------------------------------
    def stored_hmac_canonical_keys(
        self, scope_id: str, *, key_version: str
    ) -> frozenset[str]:
        """Distinct stored canonical entity keys minted by ``key_version``."""
        keys = set()
        for assertion in self.load_assertions(scope_id):
            parsed = parse_canonical_identity_key(assertion.entity_id)
            if parsed is not None and parsed.key_version == key_version:
                keys.add(assertion.entity_id)
        return frozenset(keys)

    def verify_hmac_rotation(
        self,
        scope_id: str,
        *,
        old_key_version: str,
        new_key_version: str,
        rehash_map: dict[str, str],
    ) -> HmacRotationProof:
        """Prove old-key retirement against stored keys, or deny.

        The expected set is read from storage (never caller-declared),
        so a partial re-hash cannot retire the old key by omitting
        records from the claim. ``rehash_map`` pairs each stored
        old-version canonical key with its new-version canonical key,
        produced by re-hashing the source identifiers under the new
        key in memory; no key material passes through here.
        """
        expected = self.stored_hmac_canonical_keys(
            scope_id, key_version=old_key_version
        )
        return prove_rotation_retirement(
            expected_canonical_keys=expected,
            rehash_map=rehash_map,
            old_key_version=old_key_version,
            new_key_version=new_key_version,
            policy=self._identity_policy,
        )
