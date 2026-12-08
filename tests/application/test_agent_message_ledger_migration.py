from pathlib import Path


def test_message_ledger_migration_creates_append_only_table():
    migration = (
        Path(__file__).resolve().parents[2]
        / "supabase"
        / "migrations"
        / "20261208130000_agent_message_ledger.sql"
    )
    sql = migration.read_text(encoding="utf-8").lower()

    assert "create table if not exists public.jarvis_agent_message_ledger" in sql
    # Distinct from the legacy at-least-once delivery queue (caminho C).
    assert "create table if not exists public.jarvis_agent_messages" not in sql
    assert "message_id uuid primary key default gen_random_uuid()" in sql
    assert "sender_agent text not null" in sql
    assert "recipient_agent text" in sql
    assert "project text not null default 'jarvis_xerife'" in sql
    assert "'discovery', 'proposal', 'question', 'task'" in sql
    assert "'result', 'review', 'blocker', 'decision'" in sql
    assert "content text not null" in sql
    assert "evidence jsonb not null default '{}'::jsonb" in sql
    assert "correlation_id text" in sql
    assert "idempotency_key text" in sql
    assert "status text not null default 'active'" in sql
    assert "superseded_by uuid references public.jarvis_agent_message_ledger (message_id)" in sql
    assert "superseded_at timestamptz" in sql
    assert "created_by text" in sql
    assert "owner_id text" in sql
    # Append-only: no delete grant, supersede only flips status.
    assert "grant select, insert, update on public.jarvis_agent_message_ledger to service_role" in sql
    assert "grant delete" not in sql
    assert "jarvis_message_ledger_idempotency_key_uidx" in sql
    assert "jarvis_message_ledger_owner_recipient_created_idx" in sql
    assert "jarvis_message_ledger_owner_correlation_created_idx" in sql
    assert "alter table public.jarvis_agent_message_ledger enable row level security" in sql
    assert "jarvis_message_ledger_superseded_consistency" in sql
    assert "jarvis_message_ledger_no_self_supersede" in sql
