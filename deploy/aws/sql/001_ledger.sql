-- Fatia 5 (RDS PostgreSQL): pedaco do schema do ledger, append-only.
-- Rodar uma vez na instancia do lab, consultar, apagar a instancia no
-- mesmo dia. Espelho do desenho Supabase: sem UPDATE, sem DELETE.
CREATE TABLE IF NOT EXISTS lab_receipts (
    receipt_id   text PRIMARY KEY,
    created_at   timestamptz NOT NULL DEFAULT now(),
    payload      jsonb NOT NULL,
    payload_sha256 text NOT NULL
);

CREATE OR REPLACE FUNCTION lab_receipts_append_only() RETURNS trigger AS $$
BEGIN
    RAISE EXCEPTION 'lab_receipts is append-only';
END;
$$ LANGUAGE plpgsql;

DROP TRIGGER IF EXISTS lab_receipts_no_update ON lab_receipts;
CREATE TRIGGER lab_receipts_no_update
    BEFORE UPDATE OR DELETE ON lab_receipts
    FOR EACH ROW EXECUTE FUNCTION lab_receipts_append_only();
