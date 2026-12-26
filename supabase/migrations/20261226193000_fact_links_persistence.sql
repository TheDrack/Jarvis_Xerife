-- Fact-links persistence (WM-FACT-LINKS-01 slice 3, ADR-007 section 14).
--
-- Design approved 2026-12-26 (A2 + B1 + C1): sources are NOT a fixed
-- list. The desktop brings news from many areas continuously; any
-- publisher registers dynamically, starts at its conservative
-- class-default reliability (B1: unknown = 0.20) in confidence
-- quarantine, and earns trust by history (reputation is slice 5).
-- Quarantine is a confidence state, not a door: quarantined assertions
-- enter as evidence but sustain nothing.
--
-- Contract (domain: app/domain/intelligence/fact_links.py, ingestion:
-- app/application/services/news_fact_ingestion.py):
-- * world_assertions / world_change_events / world_relations /
--   world_link_evaluations are append-only: corrections are new rows,
--   never edits. Grants enforce it (service_role SELECT+INSERT only;
--   the revoke-all-first pattern also strips the UPDATE/DELETE/TRUNCATE
--   Supabase default privileges grant on new public tables, lesson of
--   PRs #950/#951). anon/authenticated get nothing; RLS enabled with
--   no policy, matching the World Model tables.
-- * world_sources is the one mutable table (counters, last_seen,
--   quarantine state): service_role SELECT+INSERT+UPDATE, no DELETE.
-- * Record ids are deterministic UUIDv5 from scoped idempotency keys
--   (slice 1), so replay inserts nothing and reconstruction from these
--   tables reproduces the same ids and current state.
-- * UNIQUE (scope_id, idempotency_key) is the atomic claim on every
--   append-only table; scope is mandatory and never crossed.
-- * Relation vocabulary has no causality: 'affects_candidate' is the
--   strongest claim this criterion allows. A 'supported' relation must
--   carry a confidence profile (domain also requires every dimension
--   known; a null dimension caps status at 'candidate').
-- * 'no_link_found' requires checked sources and positive coverage;
--   without them the honest result is 'insufficient_coverage'.
--
-- This migration only creates empty structures. It is NOT applied to
-- production by slice 3: proof runs in a disposable PostgreSQL first
-- and applying it in production is a separate owner gate. The adapter
-- (supabase_fact_links_store) is behind a flag that defaults off.
-- Rollback: drop the five tables; nothing else depends on them.

create table if not exists public.world_sources (
    source_id text primary key check (length(source_id) between 1 and 200),
    domain text not null unique check (length(domain) between 1 and 253),
    display_name text check (length(display_name) <= 200),
    source_class text not null check (
        source_class in (
            'official', 'established_media', 'aggregator', 'social', 'unknown'
        )
    ),
    -- Confidence quarantine (B1): unknown-class sources must start
    -- quarantined; release by clean history is slice 5.
    quarantined boolean not null default true,
    first_seen_at timestamptz not null,
    last_seen_at timestamptz not null,
    items_seen bigint not null default 0 check (items_seen >= 0),
    corroborations bigint not null default 0 check (corroborations >= 0),
    contradictions bigint not null default 0 check (contradictions >= 0),
    updated_at timestamptz not null default clock_timestamp(),
    constraint world_sources_seen_order check (last_seen_at >= first_seen_at),
    constraint world_sources_unknown_quarantined check (
        source_class <> 'unknown' or quarantined
    )
);
alter table public.world_sources enable row level security;
revoke all on table public.world_sources
    from public, anon, authenticated, service_role;
grant select, insert, update on table public.world_sources to service_role;
comment on table public.world_sources is
    'Dynamically registered news sources (open sources, B1 class-default reliability, confidence quarantine); the one mutable fact-links table, counters and quarantine state only.';

create table if not exists public.world_assertions (
    assertion_id uuid primary key,
    scope_id text not null check (length(scope_id) between 1 and 200),
    entity_id text not null check (length(entity_id) between 1 and 200),
    predicate text not null check (
        predicate in (
            'price', 'index_level', 'percent_change', 'event_occurred',
            'alert_level', 'magnitude', 'status', 'headline_topic'
        )
    ),
    predicate_vocabulary_version text not null
        check (length(predicate_vocabulary_version) between 1 and 20),
    value jsonb not null check (jsonb_typeof(value) = 'object'),
    valid_from timestamptz not null,
    valid_to timestamptz,
    observed_at timestamptz not null,
    source_id text not null
        references public.world_sources (source_id),
    evidence_ref text not null check (length(evidence_ref) between 1 and 300),
    confidence jsonb check (
        confidence is null or jsonb_typeof(confidence) = 'object'
    ),
    projector_id text not null check (length(projector_id) between 1 and 120),
    projector_version text not null
        check (length(projector_version) between 1 and 40),
    idempotency_key text not null
        check (length(idempotency_key) between 1 and 300),
    recorded_at timestamptz not null default clock_timestamp(),
    constraint world_assertions_validity check (
        valid_to is null or valid_to > valid_from
    ),
    constraint world_assertions_claim_unique
        unique (scope_id, idempotency_key)
);
create index if not exists world_assertions_scope_entity_predicate_time_idx
    on public.world_assertions (scope_id, entity_id, predicate, valid_from);
create index if not exists world_assertions_source_time_idx
    on public.world_assertions (source_id, observed_at);
alter table public.world_assertions enable row level security;
revoke all on table public.world_assertions
    from public, anon, authenticated, service_role;
grant select, insert on table public.world_assertions to service_role;
comment on table public.world_assertions is
    'Append-only typed claims by one source about one entity (allegation with owner, time and 4-dimension confidence), never updated or deleted.';

create table if not exists public.world_change_events (
    change_event_id uuid primary key,
    scope_id text not null check (length(scope_id) between 1 and 200),
    entity_id text not null check (length(entity_id) between 1 and 200),
    predicate text not null check (
        predicate in (
            'price', 'index_level', 'percent_change', 'event_occurred',
            'alert_level', 'magnitude', 'status', 'headline_topic'
        )
    ),
    before_assertion_id uuid
        references public.world_assertions (assertion_id),
    after_assertion_id uuid not null
        references public.world_assertions (assertion_id),
    delta_number double precision,
    changed_at timestamptz not null,
    rule_version text not null check (length(rule_version) between 1 and 40),
    recorded_at timestamptz not null default clock_timestamp(),
    constraint world_change_events_distinct check (
        before_assertion_id is null
        or before_assertion_id <> after_assertion_id
    )
);
create index if not exists world_change_events_scope_entity_time_idx
    on public.world_change_events (scope_id, entity_id, predicate, changed_at);
alter table public.world_change_events enable row level security;
revoke all on table public.world_change_events
    from public, anon, authenticated, service_role;
grant select, insert on table public.world_change_events to service_role;
comment on table public.world_change_events is
    'Append-only derived before->after transitions from the deterministic projector; corrections are new events, never rewrites.';

create table if not exists public.world_relations (
    relation_id uuid primary key,
    scope_id text not null check (length(scope_id) between 1 and 200),
    subject_ref text not null check (length(subject_ref) between 1 and 300),
    relation_type text not null check (
        relation_type in (
            'precedes', 'co_moves_with', 'co_moves_against', 'corroborates',
            'contradicts', 'same_origin_as', 'affects_candidate'
        )
    ),
    object_ref text not null check (length(object_ref) between 1 and 300),
    strength double precision,
    method text not null check (length(method) between 1 and 120),
    method_version text not null check (length(method_version) between 1 and 40),
    evidence_refs jsonb not null check (
        jsonb_typeof(evidence_refs) = 'array'
        and jsonb_array_length(evidence_refs) between 1 and 64
    ),
    window_start timestamptz not null,
    window_end timestamptz not null,
    confidence jsonb check (
        confidence is null or jsonb_typeof(confidence) = 'object'
    ),
    status text not null check (
        status in ('candidate', 'supported', 'refuted', 'expired')
    ),
    idempotency_key text not null
        check (length(idempotency_key) between 1 and 300),
    recorded_at timestamptz not null default clock_timestamp(),
    constraint world_relations_distinct_refs check (subject_ref <> object_ref),
    constraint world_relations_window check (window_end >= window_start),
    constraint world_relations_supported_confidence check (
        status <> 'supported' or confidence is not null
    ),
    constraint world_relations_claim_unique
        unique (scope_id, idempotency_key)
);
create index if not exists world_relations_scope_subject_window_idx
    on public.world_relations (scope_id, subject_ref, window_start);
create index if not exists world_relations_scope_object_window_idx
    on public.world_relations (scope_id, object_ref, window_start);
alter table public.world_relations enable row level security;
revoke all on table public.world_relations
    from public, anon, authenticated, service_role;
grant select, insert on table public.world_relations to service_role;
comment on table public.world_relations is
    'Append-only second-order assertions linking facts with cited evidence and weakest-link confidence; no causality in this criterion.';

create table if not exists public.world_link_evaluations (
    evaluation_id uuid primary key,
    scope_id text not null check (length(scope_id) between 1 and 200),
    subject_refs jsonb not null check (
        jsonb_typeof(subject_refs) = 'array'
        and jsonb_array_length(subject_refs) between 1 and 64
    ),
    window_start timestamptz not null,
    window_end timestamptz not null,
    sources_checked jsonb not null default '[]'::jsonb check (
        jsonb_typeof(sources_checked) = 'array'
        and jsonb_array_length(sources_checked) <= 256
    ),
    coverage double precision not null check (coverage >= 0.0 and coverage <= 1.0),
    method text not null check (length(method) between 1 and 120),
    method_version text not null check (length(method_version) between 1 and 40),
    result text not null check (
        result in ('no_link_found', 'insufficient_coverage', 'not_evaluated')
    ),
    evaluated_at timestamptz not null,
    idempotency_key text not null
        check (length(idempotency_key) between 1 and 300),
    recorded_at timestamptz not null default clock_timestamp(),
    constraint world_link_evaluations_window check (window_end >= window_start),
    constraint world_link_evaluations_disconnection_coverage check (
        result <> 'no_link_found'
        or (jsonb_array_length(sources_checked) >= 1 and coverage > 0.0)
    ),
    constraint world_link_evaluations_claim_unique
        unique (scope_id, idempotency_key)
);
create index if not exists world_link_evaluations_scope_window_idx
    on public.world_link_evaluations (scope_id, window_start, evaluated_at);
alter table public.world_link_evaluations enable row level security;
revoke all on table public.world_link_evaluations
    from public, anon, authenticated, service_role;
grant select, insert on table public.world_link_evaluations to service_role;
comment on table public.world_link_evaluations is
    'Append-only link evaluations; disconnection (no_link_found) is a recorded result with declared coverage, distinct from not_evaluated.';
