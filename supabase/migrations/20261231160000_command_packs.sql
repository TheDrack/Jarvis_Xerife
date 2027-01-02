-- Command packs: comandos/automacoes como dados versionados.
-- GATE: DDL e gate do Comandante -- NAO APLICADO em producao.
-- Rollback manual (gate): drop das duas tabelas; app volta ao embutido.
begin;
create table if not exists public.jarvis_command_packs (
    pack_id text not null check (char_length(pack_id) <= 64),
    version integer not null check (version > 0),
    payload jsonb not null,
    payload_sha256 text not null check (char_length(payload_sha256) = 64),
    created_by text not null check (char_length(created_by) <= 100),
    created_at timestamptz not null default now(),
    primary key (pack_id, version)
);
create table if not exists public.jarvis_command_pack_active (
    pack_id text primary key,
    active_version integer not null,
    rollback_to integer,
    updated_by text not null,
    updated_at timestamptz not null default now()
);
alter table public.jarvis_command_packs enable row level security;
alter table public.jarvis_command_pack_active enable row level security;
-- Sem policies: anon/authenticated nao leem nem escrevem; service_role
-- (dono) escreve, leitura do cliente vai por endpoint escopado.
revoke all on public.jarvis_command_packs from anon, authenticated;
revoke all on public.jarvis_command_pack_active from anon, authenticated;
commit;
