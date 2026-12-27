# Smart Wallet – Production Database Discrepancy Report

> **Source:** Direct strictly read-only JDBC audit of Neon PostgreSQL (`neondb`, `public` schema, PostgreSQL 18.7) on `2026-12-27 08:21 UTC`.  
> **Safety:** `conn.setReadOnly(true)`, `SET TRANSACTION READ ONLY`, ended with `conn.rollback()`.

## 1. Public Schema Inventory

| Table | Row Count | Notes |
|---|---|---|
| `accounts` | 16 | Unique partial index `uq_user_default_cash` active. No `opening_balance`, `version`, or `updated_at` columns. |
| `expenses` | 427 | `created_at` is `timestamp with time zone`. |
| `incomes` | 116 | `created_at` is `timestamp without time zone` (**schema inconsistency vs `expenses`!**). |
| `sync_tombstones` | 75 | 71 `EXPENSE`, 2 `PEOPLE_LEDGER`, 2 `PERSON`. |
| `user_backup` | 6 | `payload` JSONB stores full snapshots (including `transfers`, `people`, `peopleLedger`). |
| `users` | 9 | 3 users have no backup/accounts. |
| `upcoming_payments` | 0 | Empty. |
| `daily_reminder_configs` | 0 | Empty. |
| `user_fcm_tokens` | 0 | Empty. |
| **`transfers`** | **MISSING** | Transfers exist ONLY in `user_backup.payload` JSONB. |
| **`processed_sync_operations`** | **MISSING** | No server-side idempotency table exists. |
| **`people` / `people_ledger`** | **MISSING** | Stored exclusively in `user_backup.payload` JSONB. |

## 2. Database Triggers & Integrity Checks

- **Triggers in `public` schema:** **0** (no trigger mutates balances).
- **Duplicate Cash accounts:** **0**.
- **Duplicate account names per user:** **0**.
- **Orphaned expenses / incomes:** **0**.
- **Cross-user mismatched expenses / incomes:** **0**.
- **Relational records also present in `sync_tombstones`:** **0**.
- **Negative balance accounts:** **1** (`Canara Bank`, `-₹1,500.00`, user `3679c2...50f2`).

## 3. Target Wallet (`3679c2...50f2`) Tombstone Burst Distribution

| UTC Minute Bucket | Entity Type | Count |
|---|---|---|
| `2026-11-25 15:28:00` | `PEOPLE_LEDGER` | 1 |
| `2026-12-27 08:08:00` | `PERSON` | 1 |
| `2026-12-27 08:09:00` | `EXPENSE` | **25** |
| `2026-12-27 08:10:00` | `EXPENSE` | **37** |
| `2026-12-27 08:11:00` | `EXPENSE` | **8** |

**Total `EXPENSE` tombstones in 1m 59s burst:** **70** (`08:09:22.284935` → `08:11:21.681743 UTC`).

## 4. `user_backup` JSON vs Relational Table Diff (All 6 Users)

| User (masked) | `last_sync` (UTC) | `acc` (rel/jb) | `exp` (rel/jb) | `inc` (rel/jb) | `txfr` (jb) | `tomb` | `max_exp` | `max_inc` | Missing in Rel |
|---|---|---|---|---|---|---|---|---|---|
| `3679c2...50f2` | `2026-12-27 08:11:20.59` | 3/3 | **60/61** | 27/27 | 2 | **72** | **`2026-10-16`** | **`2026-12-02`** | **1** (`73718f...6337`, ₹50, tombstoned 1.09s later) |
| `bcf452...752b` | `2026-12-25 16:31:18.60` | 5/5 | 171/170 | 29/29 | 13 | 2 | `2026-12-26` | `2026-12-20` | 0 |
| `31726a...ca6c` | `2026-12-24 17:40:44.95` | 3/3 | 126/126 | 35/35 | 7 | 0 | `2026-12-24` | `2026-12-20` | 0 |
| `8fa323...f93c` | `2026-12-12 06:10:09.23` | 3/3 | 69/69 | 25/25 | 4 | 1 | `2026-10-17` | `2026-10-21` | 0 |
| `6c0f09...2ab2` | `2026-11-12 09:29:12.45` | 1/1 | 0/0 | 0/0 | 0 | 0 | `null` | `null` | 0 |
| `77fa46...0ef9` | `2026-11-12 04:18:37.08` | 1/0 | 1/1 | 0/0 | 0 | 0 | `2026-11-12` | `null` | 0 |
