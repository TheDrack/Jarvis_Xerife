-- C1 World Model read + promotion RPCs (ADR-007).
--
-- list: keyset page of active-projection views for one canonical entity
-- in one exact scope, ordered by (observed_at, snapshot record_id).
-- promote: compare-and-swap of the active-version pointer. The snapshot
-- is reloaded in the exact scope and the replacement must describe it
-- (source, provider entity, observed_at, content hash) and use an
-- allowlisted shared identity namespace, otherwise rejected. Prior
-- projection versions are preserved; only the pointer moves.
--
-- Both functions are security definer with execute granted only to
-- service_role, same posture as world_model_persist.

create or replace function public.world_model_list_snapshots(
    p_scope_class text,
    p_scope_id text,
    p_entity_id text,
    p_cursor_observed_at timestamptz,
    p_cursor_record_id text,
    p_limit integer
)
returns jsonb
language plpgsql
security definer
set search_path = pg_catalog, public
as $$
declare
    v_limit integer := least(greatest(coalesce(p_limit, 100), 1), 500);
    v_rows jsonb;
    v_count integer;
begin
    select coalesce(jsonb_agg(item order by observed_at, record_id), '[]'::jsonb),
           count(*)
      into v_rows, v_count
      from (
        select s.observed_at,
               s.record_id,
               jsonb_build_object(
                   'snapshot', to_jsonb(s),
                   'projection', to_jsonb(p)
               ) as item
          from public.world_model_snapshots s
          join public.world_model_active_projections a
            on a.snapshot_record_id = s.record_id
          join public.world_model_projections p
            on p.record_id = a.projection_record_id
           and p.snapshot_record_id = a.snapshot_record_id
           and p.projector_version = a.projector_version
         where s.scope_class = p_scope_class
           and s.scope_id = p_scope_id
           and p.entity_id = p_entity_id
           and (
               p_cursor_observed_at is null
               or (s.observed_at, s.record_id)
                  > (p_cursor_observed_at, p_cursor_record_id)
           )
         order by s.observed_at, s.record_id
         limit v_limit + 1
      ) page;

    return jsonb_build_object(
        'records', case
            when v_count > v_limit
            then v_rows - v_limit  -- drop the lookahead row (0-based index)
            else v_rows
        end,
        'has_more', v_count > v_limit
    );
end;
$$;

revoke all on function public.world_model_list_snapshots(
    text, text, text, timestamptz, text, integer
) from public, anon, authenticated;
grant execute on function public.world_model_list_snapshots(
    text, text, text, timestamptz, text, integer
) to service_role;

create or replace function public.world_model_promote_projection(
    p_command jsonb
)
returns jsonb
language plpgsql
security definer
set search_path = pg_catalog, public
as $$
declare
    v_scope_class text := p_command ->> 'scope_class';
    v_scope_id text := p_command ->> 'scope_id';
    v_snapshot_id text := p_command ->> 'snapshot_record_id';
    v_expected text := p_command ->> 'expected_projector_version';
    v_snapshot public.world_model_snapshots%rowtype;
    v_current_version text;
    v_projection public.world_model_projections%rowtype;
    v_inserted boolean;
begin
    select * into v_snapshot
      from public.world_model_snapshots
     where record_id = v_snapshot_id
       and scope_class = v_scope_class
       and scope_id = v_scope_id
     for update;
    if not found then
        return jsonb_build_object('status', 'not_found');
    end if;

    -- The replacement must describe this exact snapshot.
    if (p_command ->> 'source_id') is distinct from v_snapshot.source_id
       or (p_command ->> 'entity_type') is distinct from v_snapshot.entity_type
       or (p_command ->> 'provider_entity_id')
          is distinct from v_snapshot.provider_entity_id
       or (p_command ->> 'observed_at')::timestamptz
          is distinct from v_snapshot.observed_at
       or (p_command ->> 'snapshot_content_hash')
          is distinct from v_snapshot.content_hash
    then
        return jsonb_build_object('status', 'rejected');
    end if;

    -- Shared identities only through allowlisted namespaces.
    if (p_command ->> 'identity_kind') = 'shared'
       and not coalesce(
           (p_command -> 'shared_identity_namespaces')
               ? (p_command ->> 'identity_namespace'),
           false
       )
    then
        return jsonb_build_object('status', 'rejected');
    end if;

    select projector_version into v_current_version
      from public.world_model_active_projections
     where snapshot_record_id = v_snapshot_id
     for update;

    if v_current_version is distinct from v_expected then
        return jsonb_build_object(
            'status', 'version_conflict',
            'current_projector_version', v_current_version
        );
    end if;

    insert into public.world_model_projections (
        record_id, snapshot_record_id, scope_class, scope_id, entity_id,
        identity_id, identity_namespace, identity_key_digest,
        identity_kind, identity_method, identity_version, source_id,
        entity_type, provider_entity_id, observed_at,
        snapshot_content_hash, projector_id, projector_version,
        projection_idempotency_key, scope_decision, recorded_at
    ) values (
        p_command ->> 'projection_record_id',
        v_snapshot_id,
        v_scope_class,
        v_scope_id,
        p_command ->> 'entity_id',
        p_command ->> 'identity_id',
        p_command ->> 'identity_namespace',
        p_command ->> 'identity_key_digest',
        p_command ->> 'identity_kind',
        p_command ->> 'identity_method',
        p_command ->> 'identity_version',
        p_command ->> 'source_id',
        p_command ->> 'entity_type',
        p_command ->> 'provider_entity_id',
        (p_command ->> 'observed_at')::timestamptz,
        p_command ->> 'snapshot_content_hash',
        p_command ->> 'projector_id',
        p_command ->> 'projector_version',
        p_command ->> 'projection_idempotency_key',
        p_command -> 'scope_decision',
        clock_timestamp()
    )
    on conflict on constraint world_model_projections_version_unique
    do nothing
    returning * into v_projection;
    v_inserted := found;

    if not v_inserted then
        select * into v_projection
          from public.world_model_projections
         where scope_class = v_scope_class
           and scope_id = v_scope_id
           and projection_idempotency_key
               = p_command ->> 'projection_idempotency_key';
        if v_projection.snapshot_record_id is distinct from v_snapshot_id then
            return jsonb_build_object('status', 'rejected');
        end if;
    end if;

    insert into public.world_model_active_projections (
        snapshot_record_id, projection_record_id, projector_version,
        updated_at
    ) values (
        v_snapshot_id, v_projection.record_id,
        v_projection.projector_version, clock_timestamp()
    )
    on conflict (snapshot_record_id) do update
        set projection_record_id = excluded.projection_record_id,
            projector_version = excluded.projector_version,
            updated_at = excluded.updated_at;

    return jsonb_build_object(
        'status', 'promoted',
        'current_projector_version', v_projection.projector_version,
        'projection', to_jsonb(v_projection)
    );
end;
$$;

revoke all on function public.world_model_promote_projection(jsonb)
    from public, anon, authenticated;
grant execute on function public.world_model_promote_projection(jsonb)
    to service_role;
