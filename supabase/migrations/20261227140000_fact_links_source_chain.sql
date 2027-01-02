-- Fact-links source chain columns (WM-FACT-LINKS-01, owner
-- decisions 2026-12-27: curated evidence map starting empty, never
-- inferred from the domain; unknown chain reduces confidence
-- without excluding and never sustains supported alone).
-- NOT applied to production by this slice; proof in disposable
-- first (ledger-postgres-e2e), production application is a
-- separate owner gate together with 20261226193000 and
-- 20261227090000. The adapter stays behind
-- JARVIS_FACT_LINKS_PERSISTENCE_ENABLED, default off.
--
-- world_sources is the one mutable table (service_role
-- SELECT+INSERT+UPDATE, no DELETE, RLS with no policy); adding
-- columns keeps those grants. Chain consistency is enforced in
-- the database, not only in the domain contract: declared
-- requires id+method+version, unknown carries no chain_id.

alter table public.world_sources
    add column if not exists chain_id text
        check (chain_id is null or length(chain_id) between 1 and 200),
    add column if not exists chain_status text not null default 'unknown'
        check (chain_status in ('declared', 'unknown')),
    add column if not exists chain_method text
        check (chain_method is null or length(chain_method) between 1 and 80),
    add column if not exists chain_version text
        check (chain_version is null or length(chain_version) between 1 and 20);

do $$
begin
    if not exists (
        select 1 from pg_constraint
        where conname = 'world_sources_chain_consistency'
          and conrelid = 'public.world_sources'::regclass
    ) then
        alter table public.world_sources
            add constraint world_sources_chain_consistency check (
                (chain_status = 'declared'
                    and chain_id is not null
                    and chain_method is not null
                    and chain_version is not null)
                or
                (chain_status = 'unknown' and chain_id is null)
            );
    end if;
end
$$;
