-- Receipts must be append-only by privilege, not only by convention.
--
-- Production verification of 20261223141428 (23/12/2026) showed a
-- service_role UPDATE succeeding: Supabase default privileges grant
-- UPDATE/DELETE/TRUNCATE to service_role on new public tables, and
-- granting SELECT/INSERT does not remove them. Same fix already applied
-- to the ledger in 20261208190000. After this migration service_role
-- keeps exactly SELECT + INSERT on receipts.
revoke update, delete, truncate
    on table public.jarvis_agent_message_receipts
    from service_role;
