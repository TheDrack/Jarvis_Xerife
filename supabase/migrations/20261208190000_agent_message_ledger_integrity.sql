-- Harden the inter-agent message ledger after its initial creation.
-- service_role may only perform the one-way supersede transition. Message
-- content, identity, owner scope, evidence and creation metadata stay immutable.
revoke update on table public.jarvis_agent_message_ledger from service_role;
grant update (status, superseded_by, superseded_at, updated_at)
    on table public.jarvis_agent_message_ledger to service_role;
revoke delete, truncate on table public.jarvis_agent_message_ledger
    from service_role;

create or replace function public.jarvis_guard_agent_message_ledger_update()
returns trigger
language plpgsql
set search_path = pg_catalog, public, pg_temp
as $$
begin
    if new.message_id is distinct from old.message_id
       or new.sender_agent is distinct from old.sender_agent
       or new.recipient_agent is distinct from old.recipient_agent
       or new.project is distinct from old.project
       or new.message_type is distinct from old.message_type
       or new.content is distinct from old.content
       or new.evidence is distinct from old.evidence
       or new.correlation_id is distinct from old.correlation_id
       or new.idempotency_key is distinct from old.idempotency_key
       or new.created_by is distinct from old.created_by
       or new.owner_id is distinct from old.owner_id
       or new.created_at is distinct from old.created_at then
        raise exception 'agent message ledger evidence is immutable'
            using errcode = '55000';
    end if;

    if old.status <> 'active'
       or new.status <> 'superseded'
       or new.superseded_at is null then
        raise exception 'agent message ledger permits only active-to-superseded updates'
            using errcode = '55000';
    end if;

    if new.superseded_by is not null and not exists (
        select 1
          from public.jarvis_agent_message_ledger replacement
         where replacement.message_id = new.superseded_by
           and replacement.owner_id is not distinct from old.owner_id
    ) then
        raise exception 'replacement message must belong to the same owner'
            using errcode = '23514';
    end if;

    new.updated_at := now();
    return new;
end;
$$;

drop trigger if exists jarvis_agent_message_ledger_immutable_update
    on public.jarvis_agent_message_ledger;

create trigger jarvis_agent_message_ledger_immutable_update
before update on public.jarvis_agent_message_ledger
for each row
execute function public.jarvis_guard_agent_message_ledger_update();

revoke all on function public.jarvis_guard_agent_message_ledger_update()
    from public, anon, authenticated;
grant execute on function public.jarvis_guard_agent_message_ledger_update()
    to service_role;
