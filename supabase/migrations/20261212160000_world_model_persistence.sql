-- World Model persistence schema (C1, ADR-007): scoped snapshot claims,
-- immutable projector versions and the active-version CAS pointer.
--
-- Design contract (domain: app/domain/intelligence/world_model_repository.py,
-- port: app/application/ports/world_model_repository.py):
-- * No second copy of the evidence. world_model_snapshots stores only the
--   ADR-004 natural-key reference (source_id, entity_type, entity_id,
--   observed_at, content_hash) with a composite FK to
--   intelligence_observation_snapshots, so a claim cannot exist without the
--   evidence row. The persist() adapter inserts the ADR-004 row first
--   (idempotent on its natural key) in the same transaction.
-- * UNIQUE (scope_class, scope_id, idempotency_key) is the atomic claim.
--   Same key + same content_hash => DUPLICATE; same key + different
--   content_hash => IDEMPOTENCY_CONFLICT. A concurrent claim blocks on the
--   unique index; the adapter bounds that wait with lock_timeout and maps
--   a timeout to IN_PROGRESS (no schema support needed beyond the unique).
-- * Projection versions are immutable and deduplicated by
--   UNIQUE (scope_class, scope_id, projection_idempotency_key): replaying
--   the same snapshot with the same projector version inserts nothing
--   (DUPLICATE); a new version inserts one row (REPROJECTED).
-- * scope_class is part of every unique key and FK because the domain
--   hashes (entity_id, projection idempotency_key) include scope_id but
--   not scope_class; two scopes sharing a scope_id must never collide.
-- * The active pointer is its own table so promotion is a single-row
--   compare-and-swap on projector_version. Prior versions are preserved.
-- * Append-only is enforced by grants: service_role gets SELECT/INSERT on
--   snapshots and projections (no UPDATE/DELETE); only the pointer table
--   also gets UPDATE, and nothing gets DELETE. RLS is enabled with no
--   policies, matching the ADR-004 tables: grants are the boundary.
-- * scope_decision is stored verbatim (jsonb) on both records so reads
--   reload the exact authorized decision the domain record carries.
--
-- This migration only creates empty structures. It does not implement
-- persist(); that adapter is a separate unit gated on this schema.

create table if not exists public.world_model_snapshots (
    record_id text primary key check (length(record_id) between 1 and 200),
    scope_class text not null check (
        scope_class in ('global', 'tenant', 'user', 'device', 'site', 'case')
    ),
    scope_id text not null check (length(scope_id) between 1 and 200),
    idempotency_key text not null check (idempotency_key ~ '^[0-9a-f]{64}$'),
    content_hash text not null check (content_hash ~ '^[0-9a-f]{64}$'),
    -- ADR-004 natural-key reference (evidence of record, never copied).
    source_id text not null check (length(source_id) between 1 and 100),
    entity_type text not null check (length(entity_type) between 1 and 80),
    provider_entity_id text not null check (length(provider_entity_id) between 1 and 160),
    observed_at timestamptz not null,
    scope_decision jsonb not null check (jsonb_typeof(scope_decision) = 'object'),
    recorded_at timestamptz not null,
    record_version integer not null default 1 check (record_version >= 1),
    constraint world_model_snapshots_claim_unique
        unique (scope_class, scope_id, idempotency_key),
    -- Enables the composite FK from projections that pins scope integrity.
    constraint world_model_snapshots_scope_unique
        unique (record_id, scope_class, scope_id),
    constraint world_model_snapshots_evidence_fk
        foreign key (source_id, entity_type, provider_entity_id, observed_at, content_hash)
        references public.intelligence_observation_snapshots
            (source_id, entity_type, entity_id, observed_at, content_hash)
);
create index if not exists world_model_snapshots_scope_observed_idx
    on public.world_model_snapshots (scope_class, scope_id, observed_at, record_id);
alter table public.world_model_snapshots enable row level security;
revoke all on table public.world_model_snapshots from public, anon, authenticated, service_role;
grant select, insert on table public.world_model_snapshots to service_role;
comment on table public.world_model_snapshots is
    'Scoped, append-only World Model claims referencing ADR-004 evidence by natural key; no payload copy.';
comment on column public.world_model_snapshots.idempotency_key is
    'SHA-256 of the scoped source event (scope, source, entity, observed_at); independent of content and projector version.';

create table if not exists public.world_model_projections (
    record_id text primary key check (length(record_id) between 1 and 200),
    snapshot_record_id text not null check (length(snapshot_record_id) between 1 and 200),
    scope_class text not null check (
        scope_class in ('global', 'tenant', 'user', 'device', 'site', 'case')
    ),
    scope_id text not null check (length(scope_id) between 1 and 200),
    entity_id text not null check (entity_id ~ '^entity:[0-9a-f]{64}$'),
    identity_id text not null check (identity_id ~ '^identity:[0-9a-f]{64}$'),
    identity_namespace text not null check (length(identity_namespace) between 1 and 200),
    identity_key_digest text not null check (identity_key_digest ~ '^[0-9a-f]{64}$'),
    identity_kind text not null check (identity_kind in ('provider', 'shared')),
    identity_method text not null check (length(identity_method) between 1 and 120),
    identity_version text not null check (length(identity_version) between 1 and 80),
    source_id text not null check (length(source_id) between 1 and 100),
    entity_type text not null check (length(entity_type) between 1 and 80),
    provider_entity_id text not null check (length(provider_entity_id) between 1 and 160),
    observed_at timestamptz not null,
    snapshot_content_hash text not null check (snapshot_content_hash ~ '^[0-9a-f]{64}$'),
    projector_id text not null check (length(projector_id) between 1 and 120),
    projector_version text not null check (length(projector_version) between 1 and 80),
    projection_idempotency_key text not null
        check (projection_idempotency_key ~ '^[0-9a-f]{64}$'),
    scope_decision jsonb not null check (jsonb_typeof(scope_decision) = 'object'),
    recorded_at timestamptz not null,
    record_version integer not null default 1 check (record_version >= 1),
    constraint world_model_projections_version_unique
        unique (scope_class, scope_id, projection_idempotency_key),
    -- Enables the composite FK from the active pointer (same snapshot only,
    -- and the pointer's declared projector_version must match the row).
    constraint world_model_projections_snapshot_unique
        unique (record_id, snapshot_record_id, projector_version),
    constraint world_model_projections_snapshot_fk
        foreign key (snapshot_record_id, scope_class, scope_id)
        references public.world_model_snapshots (record_id, scope_class, scope_id)
);
create index if not exists world_model_projections_entity_page_idx
    on public.world_model_projections
        (scope_class, scope_id, entity_id, observed_at, snapshot_record_id);
create index if not exists world_model_projections_identity_idx
    on public.world_model_projections
        (scope_class, scope_id, identity_namespace, identity_key_digest);
create index if not exists world_model_projections_snapshot_idx
    on public.world_model_projections (snapshot_record_id, recorded_at);
alter table public.world_model_projections enable row level security;
revoke all on table public.world_model_projections from public, anon, authenticated, service_role;
grant select, insert on table public.world_model_projections to service_role;
comment on table public.world_model_projections is
    'Immutable projector-version results attached to a scoped snapshot claim; versions are never updated or deleted.';
comment on column public.world_model_projections.projection_idempotency_key is
    'Deterministic SHA-256 over scope, source event, content hash, identity and projector id/version.';

create table if not exists public.world_model_active_projections (
    snapshot_record_id text primary key
        check (length(snapshot_record_id) between 1 and 200),
    projection_record_id text not null
        check (length(projection_record_id) between 1 and 200),
    projector_version text not null check (length(projector_version) between 1 and 80),
    updated_at timestamptz not null default clock_timestamp(),
    constraint world_model_active_projections_snapshot_fk
        foreign key (snapshot_record_id)
        references public.world_model_snapshots (record_id),
    -- The pointer can only target a version of the same snapshot, and its
    -- declared projector_version must be that row's real version: the CAS
    -- compares projector_version, so a divergent declaration would corrupt
    -- promotion semantics (review finding on PR #928).
    constraint world_model_active_projections_projection_fk
        foreign key (projection_record_id, snapshot_record_id, projector_version)
        references public.world_model_projections
            (record_id, snapshot_record_id, projector_version)
);
alter table public.world_model_active_projections enable row level security;
revoke all on table public.world_model_active_projections
    from public, anon, authenticated, service_role;
grant select, insert, update on table public.world_model_active_projections to service_role;
comment on table public.world_model_active_projections is
    'Active projector-version pointer per snapshot; promotion is a CAS update on projector_version, prior versions preserved.';
