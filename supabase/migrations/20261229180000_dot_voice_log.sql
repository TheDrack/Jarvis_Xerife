-- DOT voice log: append-only synced copy (arquivo apenas -- NAO APLICADO).
--
-- GATE: DDL e gate do Comandante. Este arquivo NAO foi aplicado em
-- producao nem em nenhum banco; aplicar exige aprovacao explicita dele
-- (desenho/schema), como nas migrations do WM-FACT-LINKS.
--
-- O que sobe para ca: somente texto REDIGIDO no celular, somente com o
-- consentimento ligado, nunca audio, nunca credencial, nunca registro
-- marcado "isso nao sobe" (private nem tem coluna: nao existe caminho
-- para ele chegar aqui). Registro local continua 7 dias / 500 no
-- celular; esta copia sincronizada retem 30 dias.
--
-- Append-only de verdade:
--   * UPDATE e sempre proibido (trigger), para qualquer papel.
--   * DELETE so dentro das funcoes de retencao/revogacao abaixo
--     (security definer + flag de sessao); correcao e linha nova
--     (kind='correction'), revogacao e linha nova (kind='revoke' /
--     'purge_all') que esconde o alvo na view e agenda a remocao fisica.
--   * Idempotencia: client_record_id UNIQUE -- reenvio apos ack perdido
--     e INSERT ... ON CONFLICT DO NOTHING no cliente da fila
--     (app/communication/dot/sync_queue.py gera o id deterministico).
--
-- Rollback (manual, tambem gate): drop view/funcoes/tabela
-- dot_voice_records. Nada mais no banco depende desta tabela.

begin;

create table if not exists public.dot_voice_records (
    id                      uuid primary key default gen_random_uuid(),
    client_record_id        text not null unique,
    kind                    text not null
        check (kind in ('record', 'correction', 'revoke', 'purge_all')),
    target_client_record_id text,
    device                  text check (device in ('celular', 'projetor')),
    heard_redacted          text check (char_length(heard_redacted) <= 2000),
    understood              text check (char_length(understood) <= 200),
    agent                   text
        check (agent in ('local', 'mini', 'Muse', 'chatgpt', 'nenhum')),
    answered_redacted       text check (char_length(answered_redacted) <= 2000),
    outcome                 text
        check (outcome in ('ok', 'falhou', 'recusado', 'sem_agente')),
    wake_conf               real check (wake_conf >= 0 and wake_conf <= 1),
    latency_ms              integer check (latency_ms >= 0),
    correction_note_redacted text
        check (char_length(correction_note_redacted) <= 2000),
    corrected_by            text check (char_length(corrected_by) <= 100),
    consent_epoch           integer not null default 0 check (consent_epoch >= 0),
    recorded_at             timestamptz,
    received_at             timestamptz not null default now(),
    -- Forma por kind: registro carrega o conteudo redigido; correcao
    -- aponta para o original; tombstone nao carrega conteudo nenhum.
    constraint dot_voice_kind_shape check (
        (kind = 'record'
            and device is not null and heard_redacted is not null
            and understood is not null and agent is not null
            and answered_redacted is not null and outcome is not null
            and recorded_at is not null
            and target_client_record_id is null
            and correction_note_redacted is null)
        or (kind = 'correction'
            and target_client_record_id is not null
            and correction_note_redacted is not null
            and corrected_by is not null
            and heard_redacted is null and answered_redacted is null)
        or (kind = 'revoke'
            and target_client_record_id is not null
            and heard_redacted is null and answered_redacted is null
            and correction_note_redacted is null)
        or (kind = 'purge_all'
            and target_client_record_id is null
            and heard_redacted is null and answered_redacted is null
            and correction_note_redacted is null)
    )
);

create index if not exists dot_voice_records_recorded_idx
    on public.dot_voice_records (recorded_at desc)
    where kind = 'record';
create index if not exists dot_voice_records_target_idx
    on public.dot_voice_records (target_client_record_id)
    where target_client_record_id is not null;

-- Append-only enforcement.
create or replace function public.dot_voice_append_only()
returns trigger
language plpgsql
as $$
begin
    if tg_op = 'UPDATE' then
        raise exception 'dot_voice_records e append-only: UPDATE proibido, use kind=correction';
    end if;
    if tg_op = 'DELETE'
       and coalesce(current_setting('app.dot_retention_purge', true), '') <> 'on' then
        raise exception 'dot_voice_records: DELETE so via retencao/revogacao';
    end if;
    return old;
end;
$$;

drop trigger if exists dot_voice_append_only_trg on public.dot_voice_records;
create trigger dot_voice_append_only_trg
    before update or delete on public.dot_voice_records
    for each row execute function public.dot_voice_append_only();

-- Acesso: RLS ligada e nenhuma policy para anon/authenticated = negado
-- por padrao. Quem escreve/le e o papel de servico do Jarvis (service
-- role ignora RLS); agentes leem pela rota que ja usam no ledger.
alter table public.dot_voice_records enable row level security;
revoke all on public.dot_voice_records from public, anon, authenticated;

-- Leitura corrente: registros dentro da retencao de 30 dias, sem os
-- revogados, sem nada anterior a um purge_all do mesmo epoch ou maior,
-- com as correcoes agregadas (original intacto, correcao ao lado).
create or replace view public.dot_voice_current as
select r.client_record_id,
       r.device,
       r.heard_redacted,
       r.understood,
       r.agent,
       r.answered_redacted,
       r.outcome,
       r.wake_conf,
       r.latency_ms,
       r.recorded_at,
       coalesce(
           jsonb_agg(
               jsonb_build_object('by', c.corrected_by,
                                  'note', c.correction_note_redacted,
                                  'at', c.received_at)
               order by c.received_at)
               filter (where c.id is not null),
           '[]'::jsonb) as corrections
from public.dot_voice_records r
left join public.dot_voice_records c
       on c.kind = 'correction'
      and c.target_client_record_id = r.client_record_id
where r.kind = 'record'
  and r.recorded_at >= now() - interval '30 days'
  and not exists (
        select 1 from public.dot_voice_records v
        where v.kind = 'revoke'
          and v.target_client_record_id = r.client_record_id)
  and not exists (
        select 1 from public.dot_voice_records p
        where p.kind = 'purge_all'
          and p.consent_epoch > r.consent_epoch)
group by r.id;

revoke all on public.dot_voice_current from public, anon, authenticated;

-- Retencao + revogacao fisica. Chamar por rotina agendada (gate dele
-- para agendar). Apaga: registros/correcoes com mais de 30 dias,
-- alvos revogados (e suas correcoes) e tudo anterior a purge_all.
-- Tombstones ficam ate 30 dias para alcancar replicas atrasadas.
create or replace function public.dot_voice_purge_expired()
returns integer
language plpgsql
security definer
set search_path = public
as $$
declare
    removed integer;
begin
    perform set_config('app.dot_retention_purge', 'on', true);
    with doomed as (
        select id from public.dot_voice_records
        where received_at < now() - interval '30 days'
           or (kind = 'record' and recorded_at < now() - interval '30 days')
           or client_record_id in (
                select target_client_record_id
                from public.dot_voice_records where kind = 'revoke')
           or target_client_record_id in (
                select target_client_record_id
                from public.dot_voice_records where kind = 'revoke')
           or (kind in ('record', 'correction') and exists (
                select 1 from public.dot_voice_records p
                where p.kind = 'purge_all'
                  and p.consent_epoch > dot_voice_records.consent_epoch))
    )
    delete from public.dot_voice_records
    where id in (select id from doomed);
    get diagnostics removed = row_count;
    return removed;
end;
$$;

revoke all on function public.dot_voice_purge_expired()
    from public, anon, authenticated;

commit;
