-- V006: Add durable server-side idempotency tracking (processed_sync_operations),
--       relational transfers ledger (transfers), and safe non-destructive historical
--       transfer backfill from user_backup JSONB.
--
-- SAFETY: Purely additive migration. Does NOT alter or recalculate any existing
--         account balance, expense, income, or user_backup record.
--         Historical transfers are recorded ONLY as metadata so future replays
--         hit ON CONFLICT (id) DO NOTHING and cannot double-apply financial effects.
--
-- NON-DESTRUCTIVE ROLLBACK (after live traffic):
--   DO NOT DROP transfers or processed_sync_operations once operations have been processed!
--   To roll back application code safely:
--     1. Revert Render backend & Vercel frontend deployments.
--     2. Retain processed_sync_operations and transfers tables intact for audit/idempotency.
--     3. Only DROP these tables if zero post-V006 operations have been committed.

CREATE TABLE IF NOT EXISTS processed_sync_operations (
    operation_id VARCHAR(64) PRIMARY KEY,
    user_id UUID NOT NULL,
    entity_type VARCHAR(32) NOT NULL,
    entity_id VARCHAR(64) NOT NULL,
    operation_type VARCHAR(16) NOT NULL,
    result_status VARCHAR(24) NOT NULL DEFAULT 'APPLIED',
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX IF NOT EXISTS idx_processed_sync_ops_user
    ON processed_sync_operations(user_id, created_at DESC);

CREATE TABLE IF NOT EXISTS transfers (
    id UUID PRIMARY KEY,
    user_id UUID NOT NULL,
    from_account_id UUID NOT NULL,
    to_account_id UUID NOT NULL,
    amount NUMERIC(15, 2) NOT NULL CHECK (amount > 0),
    transfer_date DATE NOT NULL,
    notes TEXT,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT fk_transfers_user FOREIGN KEY (user_id) REFERENCES users(id),
    CONSTRAINT fk_transfers_from_account FOREIGN KEY (from_account_id) REFERENCES accounts(id),
    CONSTRAINT fk_transfers_to_account FOREIGN KEY (to_account_id) REFERENCES accounts(id)
);

CREATE INDEX IF NOT EXISTS idx_transfers_user_date
    ON transfers(user_id, transfer_date DESC);

-- Safe historical transfer backfill (metadata ONLY — ZERO balance updates!).
-- Imports valid historical JSON transfers whose accounts still exist for the same user,
-- preventing future replays (e.g. from legacy queues or recovery) from re-applying them.
INSERT INTO transfers (id, user_id, from_account_id, to_account_id, amount, transfer_date, notes, created_at)
SELECT
    (elem->>'id')::uuid,
    ub.user_id,
    (elem->>'fromAccountId')::uuid,
    (elem->>'toAccountId')::uuid,
    ROUND((elem->>'amount')::numeric, 2),
    COALESCE(NULLIF(elem->>'date', '')::date, CURRENT_DATE),
    COALESCE(elem->>'notes', 'Self Transfer (historical backfill)'),
    COALESCE(ub.last_sync AT TIME ZONE 'UTC', CURRENT_TIMESTAMP)
FROM user_backup ub
CROSS JOIN LATERAL jsonb_array_elements(
    COALESCE(ub.payload->'payload'->'transfers', ub.payload->'transfers', '[]'::jsonb)
) AS elem
WHERE ub.payload IS NOT NULL
  AND (elem->>'id') ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
  AND (elem->>'fromAccountId') ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
  AND (elem->>'toAccountId') ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
  AND (elem->>'fromAccountId')::uuid <> (elem->>'toAccountId')::uuid
  AND (elem->>'amount')::numeric > 0
  AND EXISTS (SELECT 1 FROM accounts a WHERE a.id = (elem->>'fromAccountId')::uuid AND a.user_id = ub.user_id)
  AND EXISTS (SELECT 1 FROM accounts a WHERE a.id = (elem->>'toAccountId')::uuid AND a.user_id = ub.user_id)
ON CONFLICT (id) DO NOTHING;
