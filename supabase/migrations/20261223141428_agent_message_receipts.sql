-- Append-only delivery receipts for the inter-agent message ledger.
--
-- Audit chatgpt-muse-channel-audit-2026-12-23 (ChatGPT audit, Muse
-- review): the ledger proves a message was PERSISTED, but RECEIVED and
-- PROCESSED were only inferred from later messages. Receipts are new
-- immutable events referencing the original message; the ledger table
-- itself is not altered. A wrong receipt is corrected with a new
-- 'rejected' receipt carrying evidence.reason, never by editing.
--
-- Trust model: agent_id is a payload identity (same convention as
-- sender_agent in the ledger); the authenticated principal is the
-- service_role backend that inserts. Receipts therefore prove that a
-- trusted backend recorded the stage, not cryptographic agent identity.
--
-- No backfill: messages predating this migration have no receipts and
-- pending monitors must only consider messages created after it.
-- Rollback: drop table public.jarvis_agent_message_receipts; nothing in
-- the ledger depends on it.
create table if not exists public.jarvis_agent_message_receipts (
    receipt_id uuid primary key default gen_random_uuid(),
    message_id uuid not null
        references public.jarvis_agent_message_ledger (message_id),
    agent_id text not null
        check (length(btrim(agent_id)) between 1 and 200),
    stage text not null
        check (stage in ('received', 'processing', 'processed', 'rejected')),
    receipt_at timestamptz not null default now(),
    evidence jsonb not null default '{}'::jsonb,
    unique (message_id, agent_id, stage)
);

-- Pending monitor: receipts of one agent/stage in time order. The unique
-- constraint already covers lookups by message_id.
create index if not exists jarvis_message_receipts_agent_stage_time_idx
    on public.jarvis_agent_message_receipts (agent_id, stage, receipt_at);

alter table public.jarvis_agent_message_receipts enable row level security;

-- Least privilege, mirroring the ledger: service_role may only read and
-- append. No UPDATE/DELETE/TRUNCATE for anyone through the API roles,
-- and anon/authenticated get nothing (RLS enabled with no policy).
revoke all on table public.jarvis_agent_message_receipts
    from public, anon, authenticated;
grant select, insert on table public.jarvis_agent_message_receipts
    to service_role;

comment on table public.jarvis_agent_message_receipts is
    'Append-only receipts for jarvis_agent_message_ledger: received/processing/processed/rejected are immutable events, never updated or deleted; corrections are new rejected receipts with evidence.reason.';
comment on column public.jarvis_agent_message_receipts.agent_id is
    'Agent identity carried in the payload (e.g. muse, chatgpt); the authenticated principal is the inserting service_role backend.';
comment on column public.jarvis_agent_message_receipts.stage is
    'received = recipient read it; processing = work started; processed = RESULT/BLOCKER published; rejected = will not process, evidence.reason required by client convention.';
comment on column public.jarvis_agent_message_receipts.evidence is
    'JSON object backing the receipt (hashes, reply message_id, reason); never a secret.';
