-- Append-only ledger of messages between Jarvis agents (Fase 1, ADR-009).
--
-- This table is NOT the legacy at-least-once delivery queue
-- public.jarvis_agent_messages (202610230003, caminho legado C). That table
-- is a claim/ack delivery queue with leases; this one is a durable,
-- owner-scoped conversation ledger: messages are never deleted and their
-- content is never updated. A correction is a new message that references
-- the previous one through correlation_id, and/or a supersede that only
-- flips status/superseded_at (and optionally superseded_by) without
-- touching content.
--
-- Auth: the API publishes/lists only through an authenticated user
-- (get_current_user, same as POST /v1/agent-tasks). sender_agent is the
-- agent identity carried in the payload (e.g. "muse", "chatgpt") and is
-- distinct from the owner identity (created_by/owner_id). Worker tokens
-- are deliberately NOT accepted here in Fase 1: they only grant
-- text_reasoning for the task queue, and expanding them is an operator
-- decision for Fase 2. No push/notification in this phase; consumers poll
-- GET /v1/agent-messages.
create table if not exists public.jarvis_agent_message_ledger (
    message_id uuid primary key default gen_random_uuid(),
    sender_agent text not null,
    recipient_agent text,
    project text not null default 'jarvis_xerife',
    message_type text not null
        check (message_type in (
            'DISCOVERY', 'PROPOSAL', 'QUESTION', 'TASK',
            'RESULT', 'REVIEW', 'BLOCKER', 'DECISION'
        )),
    content text not null,
    evidence jsonb not null default '{}'::jsonb,
    correlation_id text,
    idempotency_key text,
    status text not null default 'active'
        check (status in ('active', 'superseded')),
    superseded_by uuid references public.jarvis_agent_message_ledger (message_id),
    superseded_at timestamptz,
    created_by text,
    owner_id text,
    created_at timestamptz not null default now(),
    updated_at timestamptz not null default now(),
    constraint jarvis_message_ledger_superseded_consistency check (
        (status = 'active' and superseded_by is null and superseded_at is null)
        or (status = 'superseded' and superseded_at is not null)
    ),
    constraint jarvis_message_ledger_no_self_supersede check (
        superseded_by is null or superseded_by <> message_id
    )
);

do $$
begin
    if not exists (
        select 1 from pg_constraint
         where conname = 'jarvis_message_ledger_sender_length_check'
           and conrelid = 'public.jarvis_agent_message_ledger'::regclass
    ) then
        alter table public.jarvis_agent_message_ledger
            add constraint jarvis_message_ledger_sender_length_check
            check (length(btrim(sender_agent)) between 1 and 200);
    end if;

    if not exists (
        select 1 from pg_constraint
         where conname = 'jarvis_message_ledger_recipient_length_check'
           and conrelid = 'public.jarvis_agent_message_ledger'::regclass
    ) then
        alter table public.jarvis_agent_message_ledger
            add constraint jarvis_message_ledger_recipient_length_check
            check (recipient_agent is null or length(btrim(recipient_agent)) between 1 and 200);
    end if;

    if not exists (
        select 1 from pg_constraint
         where conname = 'jarvis_message_ledger_project_length_check'
           and conrelid = 'public.jarvis_agent_message_ledger'::regclass
    ) then
        alter table public.jarvis_agent_message_ledger
            add constraint jarvis_message_ledger_project_length_check
            check (length(btrim(project)) between 1 and 200);
    end if;

    if not exists (
        select 1 from pg_constraint
         where conname = 'jarvis_message_ledger_content_length_check'
           and conrelid = 'public.jarvis_agent_message_ledger'::regclass
    ) then
        alter table public.jarvis_agent_message_ledger
            add constraint jarvis_message_ledger_content_length_check
            check (length(btrim(content)) between 1 and 16000);
    end if;

    if not exists (
        select 1 from pg_constraint
         where conname = 'jarvis_message_ledger_correlation_length_check'
           and conrelid = 'public.jarvis_agent_message_ledger'::regclass
    ) then
        alter table public.jarvis_agent_message_ledger
            add constraint jarvis_message_ledger_correlation_length_check
            check (correlation_id is null or length(btrim(correlation_id)) between 1 and 250);
    end if;

    if not exists (
        select 1 from pg_constraint
         where conname = 'jarvis_message_ledger_idempotency_length_check'
           and conrelid = 'public.jarvis_agent_message_ledger'::regclass
    ) then
        alter table public.jarvis_agent_message_ledger
            add constraint jarvis_message_ledger_idempotency_length_check
            check (idempotency_key is null or length(btrim(idempotency_key)) between 1 and 250);
    end if;

    if not exists (
        select 1 from pg_constraint
         where conname = 'jarvis_message_ledger_created_by_length_check'
           and conrelid = 'public.jarvis_agent_message_ledger'::regclass
    ) then
        alter table public.jarvis_agent_message_ledger
            add constraint jarvis_message_ledger_created_by_length_check
            check (created_by is null or length(btrim(created_by)) between 1 and 200);
    end if;

    if not exists (
        select 1 from pg_constraint
         where conname = 'jarvis_message_ledger_owner_id_length_check'
           and conrelid = 'public.jarvis_agent_message_ledger'::regclass
    ) then
        alter table public.jarvis_agent_message_ledger
            add constraint jarvis_message_ledger_owner_id_length_check
            check (owner_id is null or length(btrim(owner_id)) between 1 and 200);
    end if;
end
$$;

-- Idempotency: one key per sender namespace. The service inserts with
-- ON CONFLICT (idempotency_key) ... WHERE owner matches, mirroring
-- AgentTaskQueueService.enqueue; a key owned by another owner is refused.
create unique index if not exists jarvis_message_ledger_idempotency_key_uidx
    on public.jarvis_agent_message_ledger (idempotency_key)
    where idempotency_key is not null;

create index if not exists jarvis_message_ledger_owner_recipient_created_idx
    on public.jarvis_agent_message_ledger (owner_id, recipient_agent, created_at asc, message_id asc)
    where owner_id is not null;

create index if not exists jarvis_message_ledger_owner_correlation_created_idx
    on public.jarvis_agent_message_ledger (owner_id, correlation_id, created_at asc, message_id asc)
    where owner_id is not null;

create index if not exists jarvis_message_ledger_owner_sender_created_idx
    on public.jarvis_agent_message_ledger (owner_id, sender_agent, created_at asc, message_id asc)
    where owner_id is not null;

create index if not exists jarvis_message_ledger_owner_type_created_idx
    on public.jarvis_agent_message_ledger (owner_id, message_type, created_at asc, message_id asc)
    where owner_id is not null;

alter table public.jarvis_agent_message_ledger enable row level security;

-- No DELETE grant on purpose: the ledger is append-only by policy and by
-- privilege. Supersede is an UPDATE of status only, never of content.
grant select, insert, update on public.jarvis_agent_message_ledger to service_role;

comment on table public.jarvis_agent_message_ledger is
    'Append-only ledger of inter-agent messages (ADR-009, Fase 1). Content is never updated or deleted; corrections supersede.';
comment on column public.jarvis_agent_message_ledger.sender_agent is
    'Agent identity carried in the payload (e.g. muse, chatgpt); distinct from the authenticated owner.';
comment on column public.jarvis_agent_message_ledger.recipient_agent is
    'Intended recipient agent; NULL means broadcast to every agent of the owner.';
comment on column public.jarvis_agent_message_ledger.evidence is
    'JSON object with links to files, commits, tests or documents backing the message; never a secret.';
comment on column public.jarvis_agent_message_ledger.owner_id is
    'Authenticated owner scope. Reads and supersedes are restricted to this owner.';
comment on column public.jarvis_agent_message_ledger.superseded_by is
    'Replacement message for a superseded message; NULL when superseded without a replacement.';
