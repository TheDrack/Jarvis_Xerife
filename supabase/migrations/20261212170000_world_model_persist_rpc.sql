-- World Model persist() RPC (C1, ADR-007): one atomic transaction for the
-- ADR-004 evidence row, the scoped snapshot claim, the immutable projection
-- version and the active-version pointer.
--
-- Semantics (port: app/application/ports/world_model_repository.py):
-- * INSERTED: new claim and new projection version; pointer created.
-- * DUPLICATE: same claim key, same content, same projection version;
--   nothing inserted, pointer untouched (a replay never moves it back).
-- * REPROJECTED: existing claim, new projection version inserted and
--   activated. Ingestion with a new projector version is the deliberate
--   act; promote_projection remains the path for rebuild/backfill.
-- * IDEMPOTENCY_CONFLICT: same claim key, different content hash. The
--   conflicting evidence variant stays in the ADR-004 history (append-only,
--   variants preserved); no claim/projection is written or overwritten.
-- * IN_PROGRESS: the bounded lock wait (lock_timeout_ms, 100..10000)
--   expired while a concurrent claim was in flight; caller retries with
--   the same key after retry_after_seconds.
--
-- The domain layer validates the write before this call (authorized scope
-- decision, hash binding, identity allowlist); table checks re-validate
-- formats here. Scope/visibility/grants are never taken from the payload
-- as authority: the function only stores the already-authorized decision.
-- security definer + execute granted only to service_role, matching the
-- intelligence worker RPCs. No production data is touched by this file.

create or replace function public.world_model_persist(p_write jsonb)
returns jsonb
language plpgsql
security definer
set search_path = pg_catalog, public
as $$
declare
    v_lock_timeout_ms integer := coalesce((p_write ->> 'lock_timeout_ms')::integer, 2000);
    v_snapshot_id text;
    v_projection_id text;
    v_existing_hash text;
    v_existing_snapshot_id text;
    v_snapshot_inserted boolean := false;
    v_projection_inserted boolean := false;
    v_pointer_inserted boolean := false;
    v_status text;
    v_snapshot jsonb;
    v_projection jsonb;
begin
    if p_write is null or jsonb_typeof(p_write) <> 'object'
       or v_lock_timeout_ms < 100 or v_lock_timeout_ms > 10000 then
        raise exception 'invalid world model persist parameters';
    end if;
    perform set_config('lock_timeout', v_lock_timeout_ms || 'ms', true);

    -- 1. Evidence of record (ADR-004), idempotent on its natural key.
    insert into public.intelligence_observation_snapshots (
        source_id, observation_id, entity_type, entity_id,
        observed_at, content_hash, payload
    ) values (
        p_write ->> 'source_id',
        p_write ->> 'observation_id',
        p_write ->> 'entity_type',
        p_write ->> 'provider_entity_id',
        (p_write ->> 'observed_at')::timestamptz,
        p_write ->> 'content_hash',
        p_write -> 'evidence_payload'
    )
    on conflict on constraint intelligence_observation_snapshots_idempotency
    do nothing;

    -- 2. Scoped claim. A concurrent uncommitted claim makes this wait,
    --    bounded by lock_timeout (mapped to IN_PROGRESS below).
    insert into public.world_model_snapshots (
        record_id, scope_class, scope_id, idempotency_key, content_hash,
        source_id, entity_type, provider_entity_id, observed_at,
        scope_decision, recorded_at
    ) values (
        p_write ->> 'snapshot_record_id',
        p_write ->> 'scope_class',
        p_write ->> 'scope_id',
        p_write ->> 'idempotency_key',
        p_write ->> 'content_hash',
        p_write ->> 'source_id',
        p_write ->> 'entity_type',
        p_write ->> 'provider_entity_id',
        (p_write ->> 'observed_at')::timestamptz,
        p_write -> 'scope_decision',
        clock_timestamp()
    )
    on conflict on constraint world_model_snapshots_claim_unique do nothing
    returning record_id into v_snapshot_id;
    v_snapshot_inserted := v_snapshot_id is not null;

    if not v_snapshot_inserted then
        select record_id, content_hash
          into v_snapshot_id, v_existing_hash
          from public.world_model_snapshots
         where scope_class = p_write ->> 'scope_class'
           and scope_id = p_write ->> 'scope_id'
           and idempotency_key = p_write ->> 'idempotency_key';
        if v_existing_hash <> p_write ->> 'content_hash' then
            return jsonb_build_object('status', 'idempotency_conflict');
        end if;
    end if;

    -- 3. Immutable projection version, deduplicated by its scoped key.
    insert into public.world_model_projections (
        record_id, snapshot_record_id, scope_class, scope_id, entity_id,
        identity_id, identity_namespace, identity_key_digest, identity_kind,
        identity_method, identity_version, source_id, entity_type,
        provider_entity_id, observed_at, snapshot_content_hash,
        projector_id, projector_version, projection_idempotency_key,
        scope_decision, recorded_at
    ) values (
        p_write ->> 'projection_record_id',
        v_snapshot_id,
        p_write ->> 'scope_class',
        p_write ->> 'scope_id',
        p_write ->> 'entity_id',
        p_write ->> 'identity_id',
        p_write ->> 'identity_namespace',
        p_write ->> 'identity_key_digest',
        p_write ->> 'identity_kind',
        p_write ->> 'identity_method',
        p_write ->> 'identity_version',
        p_write ->> 'source_id',
        p_write ->> 'entity_type',
        p_write ->> 'provider_entity_id',
        (p_write ->> 'observed_at')::timestamptz,
        p_write ->> 'content_hash',
        p_write ->> 'projector_id',
        p_write ->> 'projector_version',
        p_write ->> 'projection_idempotency_key',
        p_write -> 'scope_decision',
        clock_timestamp()
    )
    on conflict on constraint world_model_projections_version_unique do nothing
    returning record_id into v_projection_id;
    v_projection_inserted := v_projection_id is not null;

    if not v_projection_inserted then
        select record_id, snapshot_record_id
          into v_projection_id, v_existing_snapshot_id
          from public.world_model_projections
         where scope_class = p_write ->> 'scope_class'
           and scope_id = p_write ->> 'scope_id'
           and projection_idempotency_key = p_write ->> 'projection_idempotency_key';
        if v_existing_snapshot_id <> v_snapshot_id then
            raise exception 'projection key is bound to another snapshot';
        end if;
    end if;

    -- 4. Active pointer: created on first projection, moved only when this
    --    call inserted a new version. Duplicate replays never move it.
    insert into public.world_model_active_projections (
        snapshot_record_id, projection_record_id, projector_version
    ) values (
        v_snapshot_id, v_projection_id, p_write ->> 'projector_version'
    )
    on conflict (snapshot_record_id) do nothing
    returning snapshot_record_id into v_existing_snapshot_id;
    v_pointer_inserted := v_existing_snapshot_id is not null;

    if not v_pointer_inserted and v_projection_inserted then
        update public.world_model_active_projections
           set projection_record_id = v_projection_id,
               projector_version = p_write ->> 'projector_version',
               updated_at = clock_timestamp()
         where snapshot_record_id = v_snapshot_id;
    end if;

    v_status := case
        when v_snapshot_inserted then 'inserted'
        when v_projection_inserted then 'reprojected'
        else 'duplicate'
    end;

    select to_jsonb(s) into v_snapshot
      from public.world_model_snapshots s where s.record_id = v_snapshot_id;
    select to_jsonb(p) into v_projection
      from public.world_model_projections p where p.record_id = v_projection_id;

    return jsonb_build_object(
        'status', v_status,
        'snapshot_inserted', v_snapshot_inserted,
        'projection_inserted', v_projection_inserted,
        'snapshot', v_snapshot,
        'projection', v_projection
    );
exception
    when lock_not_available then
        return jsonb_build_object(
            'status', 'in_progress',
            'retry_after_seconds',
                greatest(1, ceil(v_lock_timeout_ms / 1000.0)::integer)
        );
end;
$$;

revoke all on function public.world_model_persist(jsonb)
    from public, anon, authenticated;
grant execute on function public.world_model_persist(jsonb) to service_role;
comment on function public.world_model_persist(jsonb) is
    'Atomic World Model persist: ADR-004 evidence + scoped claim + projection version + active pointer.';
