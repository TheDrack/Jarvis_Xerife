from pathlib import Path


MIGRATION = (
    Path(__file__).resolve().parents[2]
    / "supabase"
    / "migrations"
    / "20261208190000_agent_message_ledger_integrity.sql"
)


def test_service_role_can_only_apply_a_valid_supersede_transition():
    sql = MIGRATION.read_text(encoding="utf-8").lower()
    normalized = " ".join(sql.split())

    assert "revoke update on table public.jarvis_agent_message_ledger from service_role" in normalized
    assert (
        "grant update (status, superseded_by, superseded_at, updated_at) "
        "on table public.jarvis_agent_message_ledger to service_role"
    ) in normalized
    assert "before update on public.jarvis_agent_message_ledger" in normalized
    assert "old.status <> 'active'" in normalized
    assert "new.status <> 'superseded'" in normalized
    assert "new.superseded_at is null" in normalized
    assert "new.content is distinct from old.content" in normalized
    assert "new.owner_id is distinct from old.owner_id" in normalized
    assert "revoke delete, truncate" in normalized

    assert (
        "revoke all on function public.jarvis_guard_agent_message_ledger_update() "
        "from public, anon, authenticated"
    ) in normalized
    assert (
        "grant execute on function public.jarvis_guard_agent_message_ledger_update() "
        "to service_role"
    ) in normalized
    assert "as $$" in normalized
