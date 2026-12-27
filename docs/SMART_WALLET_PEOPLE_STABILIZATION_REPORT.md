# Smart Wallet v1.0.12 – People & People Ledger Stabilization Report

**Date:** 2026-12-27  
**Base Release:** `v1.0.11` (`c1056b3126d7c1c9de6bc55e1f4f0454aedb9b13`)  
**Production Safety:** **NO production migration, commit, push, or deploy executed.** Stopped for review as requested. `smart-wallet.apk` (v1.0.11) is preserved untouched.

---

## 1. Database Schema Changes (`V007`)

File: [`V007__add_people_and_people_ledger.sql`](file:///d:/study/GitHub/Smart-Wallet-App/backend/src/main/resources/db/migration/V007__add_people_and_people_ledger.sql)

- **`people`**: `id UUID PK`, `user_id UUID NOT NULL FK(users)`, `name VARCHAR(255) NOT NULL`, `note TEXT NOT NULL DEFAULT ''`, `version BIGINT NOT NULL DEFAULT 1`, `deleted BOOLEAN NOT NULL DEFAULT FALSE`, `created_at TIMESTAMPTZ`, `updated_at TIMESTAMPTZ`, index `idx_people_user(user_id, deleted, updated_at DESC)`.
- **`people_ledger`**: `id UUID PK`, `user_id UUID NOT NULL FK(users)`, `person_id UUID NOT NULL FK(people ON DELETE CASCADE)`, `entry_date TIMESTAMPTZ`, `selected_date DATE`, `details TEXT`, `incoming_money NUMERIC(15,2) CHECK (>= 0)`, `outgoing_money NUMERIC(15,2) CHECK (>= 0)`, `version BIGINT NOT NULL DEFAULT 1`, `deleted BOOLEAN NOT NULL DEFAULT FALSE`, `created_at TIMESTAMPTZ`, `updated_at TIMESTAMPTZ`, index `idx_people_ledger_user_person(user_id, person_id, deleted, entry_date DESC)`.
- **Idempotency:** Executed **twice** with `ON_ERROR_STOP=1` on isolated PostgreSQL 17.6 — zero errors, all PKs/FKs/CHECK/indexes verified.
- **Non-Destructive Rollback:** Do **not** drop `people` or `people_ledger` after post-V007 traffic commits; revert Render/Vercel deployments while retaining both tables for audit/recovery.

---

## 2. Production Read-Only Migration Dry-Run (`user_backup` JSONB)

Inspected production Neon PostgreSQL 18.7 (`InspectPeopleProdReadOnly.java`, rolled back, zero writes):

| Entity | Total in `user_backup` | Valid UUIDs | Tombstoned | Soft-Deleted | Parent Tombstoned | Users | Expected V007 Import |
|---|---:|---:|---:|---:|---:|---:|---:|
| **`people`** | **`17`** | **`17`** | `0` | `0` | — | `3` | **`17`** |
| **`people_ledger`** | **`414`** | **`414`** | `0` | `0` | `0` | `3` | **`414`** |

- Observed JSON keys:
  - `people`: `[createdAt, deleted, id, name, note, updatedAt]`
  - `peopleLedger`: `[createdAt, date, deleted, details, id, incomingMoney, outgoingMoney, personId, selectedDate, updatedAt]`
- Original `user_backup` JSONB is **preserved intact** as recovery evidence. Backfill uses `ON CONFLICT (id) DO NOTHING` and filters out `sync_tombstones` and `deleted = true`.

---

## 3. Synchronization, Conflict Resolution & Deletion Propagation

Reuses the existing v1.0.11 `processBatchSync()` + `processed_sync_operations` + `sync_tombstones` + `syncQueue` (`schemaVersion: 2`) architecture — **no separate sync engine created**.

- **Backend ([AccountRecoveryService.java](file:///d:/study/GitHub/Smart-Wallet-App/backend/src/main/java/com/expensetracker/service/AccountRecoveryService.java)):**
  - Added `hasPeopleTable`, `hasPeopleLedgerTable`, `personBelongsToUser()`, and `isEntityTombstoned()`.
  - Full `CREATE`, `UPDATE`, and `DELETE` handling for `PERSON`/`PEOPLE` and `PEOPLE_LEDGER`/`PERSON_LEDGER`.
  - Strict `user_id` ownership validation (cross-user ops pushed to `rejectedIds`).
  - Tombstone checks block resurrection of deleted people and ledger entries (and reject ledger entries referencing deleted parents).
  - `PERSON DELETE` cascades tombstones + deletion to linked `people_ledger` entries.
  - `UPDATE` increments server-controlled `version = version + 1`.
  - `enrichWithRelationalData()` always populates `people` and `peopleLedger` from PostgreSQL relational tables (even when empty).
- **Frontend ([db.js](file:///d:/study/GitHub/Smart-Wallet-App/frontend/src/lib/db.js)):**
  - Exact decimal precision via sign-aware `roundMoney()` in `getLocalPeople()`, `getLocalPerson()`, `getLocalPersonLedger()`, and `saveLocalPersonLedgerEntry()` (fixes `₹0.10 + ₹0.20 = ₹0.30000000000000004`).
  - Accurate `updatedCount` tracking in `mergeCloudDataIntoLocal()` using `version` / `updatedAt` and field-change checks (unchanged pulls count `0` updates and show `"All data is already up to date."`).
- **Financial Isolation:** Zero code paths touch `accounts`, `expenses`, `incomes`, `transfers`, or dashboard financial totals.

---

## 4. Real PostgreSQL 17.6 Integration Test Results (`pg17_people_test.mjs`)

Executed against real `PostgreSQL 17.6` (`127.0.0.1:55432`) + newly built `backend-0.0.1-SNAPSHOT.jar` (`18082`):

| # | Scenario | Result |
|---|---|---|
| 1 | Create Person A (mobile) & Person B (web) concurrently before pull | **PASS** (both survive) |
| 2 | Add incoming ₹1,000 & outgoing ₹300 concurrently | **PASS** (balance **₹700.00**) |
| 3 | Edit incoming ₹1,000 → ₹1,500 | **PASS** (balance **₹1,200.00**) |
| 4 | Delete outgoing ₹300 | **PASS** (balance **₹1,500.00**) |
| 5 | 50× repeated pulls | **PASS** (balance **₹1,500.00**, 2 people, 1 entry) |
| 6 | Concurrent note edit + ₹0.10 + ₹0.20 decimal entries | **PASS** (note updated & balance **₹1,500.30**) |
| 7 | Delete Person B + attempt stale `CREATE` resurrection | **PASS** (blocked by tombstone) |
| 8 | Add ledger entry for deleted Person B | **PASS** (rejected into `rejectedIds`) |
| 9 | Cross-user `PERSON` & `PEOPLE_LEDGER` attacks | **PASS** (both rejected) |
| 10 | Wallet isolation check across all People operations | **PASS** (`Cash=465.00` unchanged) |
| 11 | 5× parallel duplicate `PEOPLE_LEDGER` op replay | **PASS** (applied once, **₹1,550.30**) |
| 12 | Server-side version increment | **PASS** (`person v2`, `ledger v2`) |

**Additional Builds & Suites:**
- Spring Boot `mvnw.cmd package`: **BUILD SUCCESS** (`21 tests run, 0 failures, 0 errors`).
- Frontend `stabilizationSuite.test.js` & `peopleSyncAndPdfReport.test.js`: **all passed**.
- Frontend `npm run build`: **built in 3.30s**.

---

## 5. Candidate APK & v1.0.11 Compatibility

| Property | Preserved v1.0.11 (`smart-wallet.apk`) | Candidate v1.0.12 (`smart-wallet-v1.0.12-candidate.apk`) |
|---|---|---|
| **Version / Code** | `1.0.11` (`versionCode 11`) | **`1.0.12` (`versionCode 12`)** |
| **File Size** | `16,567,560 bytes` | **`16,567,720 bytes`** |
| **SHA-256** | `D2877B00D36C47ED08BF2E90EE6FD91DC76A4B69EEE7559DDEF215B76320881B` | **`C84409D25091B808488422E9EE25A6057DE5D4F7FB5B334CBFA0C19FAC9B74F6`** |
| **Embedded JS Bundle** | `index-OCfZYoZL.js` | **`index-BFiP48v1.js`** (`5A5D47D82B7874CE157130613F2A1223D46E18AAA766D6F602B8C767A2626958` — exact match to `dist/`) |
| **Signer SHA-256** | `4e6b5a38...41bd` | **`4e6b5a38...41bd`** *(identical — in-place upgrade compatible)* |

---

## 6. Deployment Procedure (Ready Upon Your Approval)

1. Apply **`V007__add_people_and_people_ledger.sql`** to Neon PostgreSQL (`ON_ERROR_STOP=1`) — verify `people = 17`, `people_ledger = 414`, and zero change to `SUM(accounts.current_balance)`.
2. Commit & push the 4 modified/added files (`V007__add_people_and_people_ledger.sql`, `AccountRecoveryService.java`, `frontend/src/lib/db.js`, `frontend/android/app/build.gradle`).
3. Wait for Render (`hasPeople=true, hasPeopleLedger=true`) and Vercel deployments to go live.
4. Promote `smart-wallet-v1.0.12-candidate.apk` to `smart-wallet.apk` (preserving v1.0.11 separately) and distribute for in-place update.
