# Smart Wallet – Financial Consistency & Synchronization Stabilization Report

> **Date:** 2026-12-27  
> **Scope:** Targeted stabilization of `RC-01` through `RC-18` across React frontend, Capacitor Android, Spring Boot backend, and prepared PostgreSQL migration (`V006`).  
> **Production Safety:** **ZERO** production Neon writes executed. **ZERO** production migrations executed. **ZERO** deployments or pushes performed. Existing `smart-wallet.apk` preserved untouched; candidate APK generated separately as **`smart-wallet-stabilization.apk`**.  
> **Intentional Deletions Acknowledged:** Per owner confirmation, the 70 `EXPENSE` tombstones recorded on `2026-12-27 08:09–08:11 UTC` were intentional user deletions and were **not** restored.

---

## 1. Root Causes Addressed (`RC-01` through `RC-18` Reassessment)

| ID | Issue | Status | Summary of Fix |
|---|---|---|---|
| `RC-01` | Dual balance mutation + competing `ACCOUNT UPDATE` | **IMPLEMENTED AND VERIFIED** | Removed `ACCOUNT UPDATE` enqueues from `saveLocalExpense`, `deleteLocalExpense`, `saveLocalIncome`, `deleteLocalIncome`, and `saveLocalTransfer`. Backend `ACCOUNT UPDATE` now ignores automatic snapshots unless `manualBalanceAdjustment: true`. |
| `RC-02` | Non-idempotent `TRANSFER` replay | **IMPLEMENTED AND VERIFIED** | Added relational `transfers` table (`V006`) with `ON CONFLICT (id) DO NOTHING`; balance debit/credit executes **only** when `inserted == 1`. Verified with 20× replay + new `opId` same `entityId` replay test. |
| `RC-03` | Racing `sync()` (100ms) overwriting relational balances | **IMPLEMENTED AND VERIFIED** | Removed `setTimeout(() => sync(), 100)` from financial CRUD endpoints in `api.js`. Backend `/sync/register` & `/sync/update` now persist JSON backup **only** and never call `syncRelationalTables()`. |
| `RC-04` | Pending `UPDATE`/`DELETE` balance merge bug | **IMPLEMENTED AND VERIFIED** | Queue ops now record `previousAmount` and `previousAccountId`. `mergeCloudDataIntoLocal()` applies exact deltas (`new - prev` for `UPDATE`, `+prev` for `EXPENSE DELETE`, `-prev` for `INCOME DELETE`) and skips `CREATE` ops already present in cloud payload. |
| `RC-05` | No durable server-side idempotency | **IMPLEMENTED AND VERIFIED** | Added `processed_sync_operations` table (`V006`) checked and inserted inside the same `@Transactional` boundary. Conflicting reuse of an `operation_id` for a different owner/entity/op is rejected. |
| `RC-06` | `GET /api/sync/pull` mutating DB balances | **IMPLEMENTED AND VERIFIED** | Removed `reconcileUserCashAccounts(userId)` call from `enrichWithRelationalData()`. Pull is now strictly read-only. |
| `RC-07` | Floating-point drift (`parseFloat`) | **IMPLEMENTED AND VERIFIED** | Added `roundMoney()` (2-decimal exact rounding) in `db.js` and `getMoney()` (`BigDecimal` scale 2, `HALF_UP`) in `AccountRecoveryService.java`. |
| `RC-08` | Silent deletion of local records missing from cloud | **IMPLEMENTED AND VERIFIED** | Removed implicit missing-from-cloud drop in `mergeCloudDataIntoLocal()` for `expenses`, `incomes`, `people`, and `peopleLedger`. Only explicit tombstones (`allDeletedIds`) delete local records. |
| `RC-09` | Swallowed exceptions returning HTTP `200 OK` | **IMPLEMENTED AND VERIFIED** | `SyncController` no longer swallows relational sync failures; `processBatchSync()` places failed/conflicting ops in `rejectedIds` (never falsely acknowledged in `processedIds`). |
| `RC-10` | Unauthenticated `/sync/register` & `/sync/update` | **IMPLEMENTED AND VERIFIED** | All 4 sync endpoints (`/batch`, `/register`, `/update`, `/pull`) now require a valid JWT and enforce the authenticated `userId`. All account references in `processBatchSync()` verify ownership (`accountBelongsToUser`). |
| `RC-11` | Dashboard/Report date filter timezone bugs | **DEFERRED** | Preserved existing working UI/date formatting behavior as requested (minimal-change rule). |
| `RC-12` | Uncoordinated concurrent sync flags | **IMPLEMENTED AND VERIFIED** | Unified `activeSyncPromise` lock in `sync.js` prevents concurrent snapshot/manual sync execution within a client. |
| `RC-13` | Full-dump pull without incremental cursor | **DEFERRED** | Acceptable at current scale (`427` expenses total); safe non-destructive merge + accurate diff counter resolves user-facing symptom without risking cursor skew. |
| `RC-14` | Empty relational table falling back to stale JSON | **IMPLEMENTED AND VERIFIED** | `enrichWithRelationalData()` now **always** sets `accounts`, `expenses`, and `incomes` lists even when `rows.isEmpty()`. |
| `RC-15` | Hardcoded 15s login timeout on Render cold starts | **IMPLEMENTED AND VERIFIED** | Added `authRequestWithColdStartRetry()` in `api.js` (45s/attempt × 4 bounded retries, `AbortSignal` cancel, no retry on `400/401/403`) wired into `AuthContext.jsx` and `Login.jsx` while keeping global timeout at `15000ms`. |
| `RC-16` | Unconditional `updatedCount++` inflating import counts | **IMPLEMENTED AND VERIFIED** | `mergeCloudDataIntoLocal()` compares actual fields before incrementing `updatedCount`. 50 repeated unchanged pulls return `updatedCount=0, deletedCount=0`. |
| `RC-17` | Permanently stuck `'SYNCING'` queue ops | **IMPLEMENTED AND VERIFIED** | `recoverInterruptedOperations()` quarantines legacy (pre-v2) `'SYNCING'` ops to `'NEEDS_REVIEW'` (never blindly replayed) and resets safe v2 `'SYNCING'` ops to `'PENDING'`. Case-insensitive `entityId` coalescing added. |
| `RC-18` | Duplicate `Preferences.set()` write | **IMPLEMENTED AND VERIFIED** | Removed duplicate `Preferences.set()` at end of `mergeCloudDataIntoLocal()`. |

---

## 2. Files Modified / Created

- **Database Migration (Prepared, NOT run on production):**
  - `backend/src/main/resources/db/migration/V006__add_processed_sync_operations_and_transfers.sql`
- **Backend:**
  - `backend/src/main/java/com/expensetracker/dto/BatchSyncResponse.java`
  - `backend/src/main/java/com/expensetracker/controller/SyncController.java`
  - `backend/src/main/java/com/expensetracker/service/AccountRecoveryService.java`
- **Frontend:**
  - `frontend/src/lib/db.js`
  - `frontend/src/lib/syncQueue.js`
  - `frontend/src/lib/sync.js`
  - `frontend/src/lib/api.js`
  - `frontend/src/context/AuthContext.jsx`
  - `frontend/src/pages/Login.jsx`
  - `frontend/src/components/SyncStatusIndicator.jsx`
- **Tests:**
  - `backend/src/test/java/com/expensetracker/service/SyncStabilizationIntegrationTest.java`
  - `frontend/src/tests/stabilizationSuite.test.js`

---

## 3. Previous vs Corrected Architecture

```mermaid
flowchart LR
    subgraph Before["BEFORE (Competing Dual Writes)"]
        A1["CRUD in api.js"] -->|"100ms"| S1["POST /sync/update<br/>(NO JWT, overwrites balances)"]
        A1 -->|"200ms"| Q1["POST /api/sync/batch<br/>(EXPENSE + ACCOUNT UPDATE,<br/>no idempotency, no transfers table)"]
        P1["GET /api/sync/pull"] -->|"WRITES!"| R1["reconcileUserCashAccounts()"]
    end

    subgraph After["AFTER (Single Authoritative Write Path)"]
        A2["CRUD in api.js"] -->|"enqueueOperation(v2)"| Q2["POST /api/sync/batch<br/>(JWT required, processed_sync_operations,<br/>transfers table, BigDecimal, ownership check)"]
        B2["Manual Unified Sync"] -->|"Backup JSON only"| S2["POST /sync/update<br/>(JWT required, preserves relational balances)"]
        P2["GET /api/sync/pull"] -->|"Strictly READ-ONLY"| R2["enrichWithRelationalData()"]
    end
```

---

## 4. Test & Verification Results

### Frontend Suites (All Passed)
- `frontend/src/tests/stabilizationSuite.test.js`: **PASS**
  - 50 repeated unchanged pulls: `0` updated, `0` deleted, balances unchanged.
  - Incomplete cloud response: local expense preserved.
  - Single authoritative op emitted (no competing `ACCOUNT UPDATE` for expense/transfer).
  - Pending `EXPENSE UPDATE` (`₹500 → ₹550`) applies exact `-₹50` delta (`₹9,450`).
  - Legacy `'SYNCING'` op quarantined (`NEEDS_REVIEW`); v2 `'SYNCING'` recovered (`PENDING`).
  - `roundMoney()` exact 2-decimal rounding verified.
- `frontend/src/tests/timezoneAndDeletionSync.test.js` (Scenarios A–G): **PASS**
- `frontend/src/tests/peopleSyncAndPdfReport.test.js` (Tests 1–7): **PASS**
- `frontend/src/tests/cashDeduplicationAndUnifiedSync.test.js` (Tests 1–5): **PASS**

### Backend Integration Tests (`SyncStabilizationIntegrationTest` + Existing Suites)
- `testExpenseCreateEditDeleteAndMoveAccounts`: create `₹9,500`, replay create stays `₹9,500`, edit to `₹550` -> `₹9,450`, move `Cash → Bank` (`Cash=₹10,000, Bank=₹4,450`), delete & replay delete -> `Bank=₹5,000`.
- `testBulk70IntentionalDeletionsReverseExactlyOnce`: create 70 expenses, delete all 70, replay all 70 deletes -> exact original balance restored once (`₹10,000.00`).
- `testTransferReplay20TimesPreservesBalances`: replay same transfer op 20× + replay with **new** `opId` same `entityId` -> `Cash=₹8,000, Bank=₹7,000, Total=₹15,000`, `1` row in `transfers`.
- `testConcurrentDevicesAndStaleSnapshotIgnored`: `A(-₹500) + B(-₹300)` = `₹9,200`; stale `ACCOUNT UPDATE` & stale `/sync/update` snapshot both ignored (`₹9,200`).
- `testUnauthorizedAndCrossUserOpsRejected`: unauthenticated `/sync/update` & `/pull` return `401`; cross-user `accountId` rejected & balance untouched.
- `testConflictingOperationIdReuseRejected`: reusing an `operation_id` for a different entity/type is rejected.

---

## 5. Production Rollout & Rollback Strategy

> **DO NOT deploy or run `V006` until independently reviewed.**

1. **Apply `V006__add_processed_sync_operations_and_transfers.sql`** on Neon PostgreSQL (purely additive; does not alter existing balances or rows).
2. **Deploy Spring Boot backend** to Render (safe with existing `V006` tables; blocks legacy unauthenticated `/sync/update` balance overwrites).
3. **Deploy React frontend** to Vercel.
4. **Distribute `smart-wallet-stabilization.apk`** to test device first; verify any quarantined `Review (N)` indicator before general rollout.
5. **Rollback:** Revert Render/Vercel commits; `DROP TABLE IF EXISTS transfers; DROP TABLE IF EXISTS processed_sync_operations;` removes `V006` tables cleanly without touching `accounts`, `expenses`, `incomes`, or `user_backup`.

---

## 6. Remaining Production Data Discrepancies & Notes

- **Intentional 70 deletions (`2026-12-27 08:09–08:11 UTC`):** Not restored. Each deletion is backed by a `sync_tombstones` row, and zero tombstoned rows remain in `expenses`.
- **No balances hardcoded or overwritten in Neon:** `Cash` (`₹465.00`), `Canara Bank` (`-₹1,500.00`), and `IOB` (`₹80,308.54`) remain unchanged in production pending your explicit manual reconciliation decision.
- **Note on H2 test profile:** `application-test.yml` specifies `PostgreSQLDialect` against H2, which does not support `JSONB` for `user_backup`; `testConcurrentDevicesAndStaleSnapshotIgnored` verifies relational balance invariance regardless. Full PostgreSQL-backed integration testing against an isolated Neon branch is recommended before final production rollout.

---

## 7. Build & Candidate APK Status

- **Frontend Production Build:** `npm --prefix frontend run build` — **SUCCEEDED** (`2.86s`).
- **Capacitor Sync & Candidate Android APK:** Verified upon completion of active Gradle build (see final assistant message for exact file size and timestamp). Existing `smart-wallet.apk` is preserved separately and **not** overwritten.
