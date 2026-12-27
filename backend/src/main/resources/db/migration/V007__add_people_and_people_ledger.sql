-- V007: Add dedicated relational tables for People and People Ledger
--       with strict ownership constraints, versioning, NUMERIC(15,2) precision,
--       and safe idempotent backfill from user_backup JSONB.
--
-- FINANCIAL ISOLATION: People and People Ledger are completely independent of
--   accounts, expenses, incomes, and transfers. Zero wallet balances are touched.
--
-- SAFETY: Purely additive. Preserves original user_backup JSONB intact as recovery evidence.
--         Respects sync_tombstones and deleted flags; never resurrects deleted records.
--
-- NON-DESTRUCTIVE ROLLBACK (after live traffic):
--   DO NOT DROP people or people_ledger once post-V007 operations have been committed.
--   Revert Render & Vercel deployments while retaining both tables for audit/recovery.

CREATE TABLE IF NOT EXISTS people (
    id UUID PRIMARY KEY,
    user_id UUID NOT NULL,
    name VARCHAR(255) NOT NULL,
    note TEXT NOT NULL DEFAULT '',
    version BIGINT NOT NULL DEFAULT 1,
    deleted BOOLEAN NOT NULL DEFAULT FALSE,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT fk_people_user FOREIGN KEY (user_id) REFERENCES users(id)
);

CREATE INDEX IF NOT EXISTS idx_people_user
    ON people(user_id, deleted, updated_at DESC);

CREATE TABLE IF NOT EXISTS people_ledger (
    id UUID PRIMARY KEY,
    user_id UUID NOT NULL,
    person_id UUID NOT NULL,
    entry_date TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    selected_date DATE,
    details TEXT NOT NULL DEFAULT '',
    incoming_money NUMERIC(15, 2) NOT NULL DEFAULT 0 CHECK (incoming_money >= 0),
    outgoing_money NUMERIC(15, 2) NOT NULL DEFAULT 0 CHECK (outgoing_money >= 0),
    version BIGINT NOT NULL DEFAULT 1,
    deleted BOOLEAN NOT NULL DEFAULT FALSE,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT fk_people_ledger_user FOREIGN KEY (user_id) REFERENCES users(id),
    CONSTRAINT fk_people_ledger_person FOREIGN KEY (person_id) REFERENCES people(id) ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS idx_people_ledger_user_person
    ON people_ledger(user_id, person_id, deleted, entry_date DESC);

-- Idempotent backfill: people from user_backup JSONB (respecting tombstones & soft-deletes)
INSERT INTO people (id, user_id, name, note, version, deleted, created_at, updated_at)
SELECT
    (elem->>'id')::uuid,
    ub.user_id,
    COALESCE(NULLIF(BTRIM(elem->>'name'), ''), 'Unnamed'),
    COALESCE(elem->>'note', ''),
    1,
    FALSE,
    COALESCE(NULLIF(elem->>'createdAt', '')::timestamptz, CURRENT_TIMESTAMP),
    COALESCE(NULLIF(elem->>'updatedAt', '')::timestamptz, NULLIF(elem->>'createdAt', '')::timestamptz, CURRENT_TIMESTAMP)
FROM user_backup ub
CROSS JOIN LATERAL jsonb_array_elements(
    COALESCE(ub.payload->'payload'->'people', ub.payload->'people', '[]'::jsonb)
) AS elem
WHERE ub.payload IS NOT NULL
  AND (elem->>'id') ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
  AND COALESCE(LOWER(elem->>'deleted'), 'false') <> 'true'
  AND NOT EXISTS (
      SELECT 1 FROM sync_tombstones t
      WHERE t.user_id = ub.user_id AND LOWER(t.id) = LOWER(elem->>'id')
  )
ON CONFLICT (id) DO NOTHING;

-- Idempotent backfill: people_ledger from user_backup JSONB (only for valid existing people of same user)
INSERT INTO people_ledger (id, user_id, person_id, entry_date, selected_date, details, incoming_money, outgoing_money, version, deleted, created_at, updated_at)
SELECT
    (elem->>'id')::uuid,
    ub.user_id,
    (elem->>'personId')::uuid,
    COALESCE(NULLIF(elem->>'date', '')::timestamptz, NULLIF(elem->>'createdAt', '')::timestamptz, CURRENT_TIMESTAMP),
    CASE
        WHEN NULLIF(elem->>'selectedDate', '') ~ '^\d{4}-\d{2}-\d{2}$' THEN (elem->>'selectedDate')::date
        ELSE NULL
    END,
    COALESCE(elem->>'details', ''),
    GREATEST(0, ROUND(COALESCE(NULLIF(elem->>'incomingMoney', '')::numeric, 0), 2)),
    GREATEST(0, ROUND(COALESCE(NULLIF(elem->>'outgoingMoney', '')::numeric, 0), 2)),
    1,
    FALSE,
    COALESCE(NULLIF(elem->>'createdAt', '')::timestamptz, CURRENT_TIMESTAMP),
    COALESCE(NULLIF(elem->>'updatedAt', '')::timestamptz, NULLIF(elem->>'createdAt', '')::timestamptz, CURRENT_TIMESTAMP)
FROM user_backup ub
CROSS JOIN LATERAL jsonb_array_elements(
    COALESCE(ub.payload->'payload'->'peopleLedger', ub.payload->'peopleLedger', '[]'::jsonb)
) AS elem
WHERE ub.payload IS NOT NULL
  AND (elem->>'id') ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
  AND (elem->>'personId') ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
  AND COALESCE(LOWER(elem->>'deleted'), 'false') <> 'true'
  AND EXISTS (SELECT 1 FROM people p WHERE p.id = (elem->>'personId')::uuid AND p.user_id = ub.user_id)
  AND NOT EXISTS (
      SELECT 1 FROM sync_tombstones t
      WHERE t.user_id = ub.user_id AND (LOWER(t.id) = LOWER(elem->>'id') OR LOWER(t.id) = LOWER(elem->>'personId'))
  )
ON CONFLICT (id) DO NOTHING;
