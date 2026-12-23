from pathlib import Path


MIGRATION = (
    Path(__file__).resolve().parents[2]
    / "supabase"
    / "migrations"
    / "20261223141428_agent_message_receipts.sql"
)


def _normalized() -> str:
    return " ".join(MIGRATION.read_text(encoding="utf-8").lower().split())


def test_receipts_table_is_append_only_events():
    sql = _normalized()

    assert "create table if not exists public.jarvis_agent_message_receipts" in sql
    assert (
        "message_id uuid not null references "
        "public.jarvis_agent_message_ledger (message_id)"
    ) in sql
    assert "stage in ('received', 'processing', 'processed', 'rejected')" in sql
    assert "unique (message_id, agent_id, stage)" in sql
    # The ledger itself must not be altered by this migration.
    assert "alter table public.jarvis_agent_message_ledger" not in sql
    # Rollback is documented in a comment only; no destructive statement.
    assert "drop table public" not in sql.replace(
        "rollback: drop table public.jarvis_agent_message_receipts;", ""
    )


def test_receipts_least_privilege():
    sql = _normalized()

    assert (
        "alter table public.jarvis_agent_message_receipts "
        "enable row level security"
    ) in sql
    assert (
        "revoke all on table public.jarvis_agent_message_receipts "
        "from public, anon, authenticated"
    ) in sql
    assert (
        "grant select, insert on table public.jarvis_agent_message_receipts "
        "to service_role"
    ) in sql
    # Append-only by privilege: no mutation grants anywhere.
    assert "grant update" not in sql
    assert "grant delete" not in sql
    assert "create policy" not in sql


def test_receipts_mutation_revoked_from_service_role():
    # Production verification showed Supabase default privileges grant
    # UPDATE/DELETE/TRUNCATE to service_role on new tables; the follow-up
    # migration must revoke them explicitly.
    fix = (
        Path(__file__).resolve().parents[2]
        / "supabase"
        / "migrations"
        / "20261223143401_agent_message_receipts_revoke_mutation.sql"
    )
    sql = " ".join(fix.read_text(encoding="utf-8").lower().split())

    assert (
        "revoke update, delete, truncate "
        "on table public.jarvis_agent_message_receipts from service_role"
    ) in sql


def test_receipts_monitor_index_and_comment():
    sql = _normalized()

    assert (
        "create index if not exists "
        "jarvis_message_receipts_agent_stage_time_idx "
        "on public.jarvis_agent_message_receipts (agent_id, stage, receipt_at)"
    ) in sql
    assert "comment on table public.jarvis_agent_message_receipts" in sql
    assert "append-only" in sql
