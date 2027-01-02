-- Fact-links origins persistence (WM-FACT-LINKS-01 slice 4 prep,
-- finding E of Claude's review, owner decision 2026-12-27: origins
-- enter the NEXT DDL gate, together with 20261226193000).
-- NOT applied to production by this slice; proof in disposable first,
-- production application is a separate owner gate.
-- Append-only like the other fact-links tables: service_role
-- SELECT+INSERT only, revoke-all-first, RLS with no policy.

create table if not exists public.world_origins (
    origin_id text primary key check (length(origin_id) between 1 and 200),
    scope_id text not null check (length(scope_id) between 1 and 200),
    representative_hash text not null check (length(representative_hash) = 64),
    first_observed_at timestamptz not null,
    idempotency_key text not null check (length(idempotency_key) between 1 and 300),
    unique (scope_id, idempotency_key)
);

create table if not exists public.world_propagations (
    scope_id text not null check (length(scope_id) between 1 and 200),
    origin_id text not null references public.world_origins(origin_id),
    source_id text not null check (length(source_id) between 1 and 200),
    content_hash text not null check (length(content_hash) = 64),
    observed_at timestamptz not null,
    idempotency_key text not null check (length(idempotency_key) between 1 and 300),
    primary key (scope_id, idempotency_key)
);

alter table public.world_origins enable row level security;
alter table public.world_propagations enable row level security;

revoke all on public.world_origins from anon, authenticated, service_role;
revoke all on public.world_propagations from anon, authenticated, service_role;
grant select, insert on public.world_origins to service_role;
grant select, insert on public.world_propagations to service_role;
