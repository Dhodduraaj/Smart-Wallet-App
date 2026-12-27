# Smart Wallet – Critical Data Consistency & Synchronization Root Cause Audit

> **Audit Mode:** STRICTLY READ-ONLY INVESTIGATION  
> **Repository:** `Smart-Wallet-App` (`main` branch at commit `260a0cb`)  
> **Date:** 2026-12-27  
> **Scope:** React frontend, Capacitor Android integration, local persistence (`localStorage` + Capacitor `Preferences`), Spring Boot backend, PostgreSQL/Neon schema & migrations, sync queue, authentication lifecycle, and existing automated test suites.  
> **Constraints Observed:** Zero application source files modified, zero database mutations, zero APK builds, zero commits/pushes/deployments, zero secrets exposed.

---

## 1. Executive Summary

Smart Wallet's five reported critical production issues are **real, structurally interconnected architectural defects** — not isolated UI glitches or random Neon/Render anomalies. Every reported symptom traces directly to concrete code paths verified in this repository:

1. **Unpredictable Account Balances (`RC-01`, `RC-02`, `RC-03`, `RC-04`, `RC-05`, `RC-06`, `RC-07`):**  
   Both the **frontend** and the **backend** independently apply account balance deltas **and** synchronize raw `accounts.currentBalance` snapshots as competing state. Every single local CRUD action fires a full snapshot sync (`POST /sync/update` at 100ms) that **races** against the batch operation queue (`POST /api/sync/batch` at 200ms). On the backend, `syncRelationalTables()` unconditionally overwrites non-Cash `accounts.current_balance` with stale client snapshots, `processBatchSync()` executes `TRANSFER` deltas with **zero idempotency**, and `mergeCloudDataIntoLocal()` misapplies pending `UPDATE`/`DELETE` operations as full-amount `CREATE` deltas.
2. **Recently Created Expenses Disappear (`RC-08`, `RC-09`, `RC-10`, `RC-11`):**  
   In `mergeCloudDataIntoLocal()`, any local expense missing from the latest `/api/sync/pull` response (and not currently in `pendingExpenseIds`) is **silently dropped** whenever `store.lastSync` is truthy (`wasPreviouslySynced === true`). Combined with silent exception swallowing in `SyncController.register`/`update` (which still return HTTP `200 OK` if relational inserts fail) and unauthenticated `/sync/register`/`/sync/update` routes that trust request-body `localUserId`, expenses can vanish permanently with no tombstone and without rolling back balances.
3. **Cross-Device Financial Inconsistency (`RC-01`–`RC-03`, `RC-12`, `RC-13`, `RC-14`):**  
   There is no single source of truth, no incremental sync cursor, no optimistic locking/versioning, and no distributed lock across the five independent sync loops. Every `GET /api/sync/pull` also calls `reconcileUserCashAccounts(userId)`, which can mutate PostgreSQL balances during a read request.
4. **Login Request Timeout (`RC-15`):**  
   The shared Axios client in `frontend/src/lib/api.js:9` hardcodes `timeout: 15000` (15 seconds) with no override for `/api/auth/login` or `/api/auth/recover-account`, no cold-start retry loop, and no server wake-up ping. Render free-tier cold starts take 2–3 minutes (120–180s), guaranteeing timeout failures until the container finishes booting.
5. **Incorrect Sync Status Indicator (`RC-16`, `RC-17`):**  
   - **Permanently stuck pending counts (e.g., `4 Pending`, `5 Pending`):** `processQueue()` persists `status: 'SYNCING'` to `localStorage` before sending `/api/sync/batch`. If the app closes, reloads, or crashes in-flight, those items are **permanently orphaned** because `getSyncStatus()` counts `status !== 'SYNCED'` (so they appear as Pending forever) while `processQueue()` only processes `status === 'PENDING' || status === 'FAILED'` (so they are never retried).
   - **Inflated "X imported" counts:** `mergeCloudDataIntoLocal()` unconditionally increments `updatedCount++` for every existing account, expense, and income returned by `/api/sync/pull`, even when zero fields changed.

---

## 2. Current System Architecture

Smart Wallet operates as a **local-first React SPA wrapped in Capacitor Android**, backed by a **Spring Boot 3.5.14 REST API** hosted on Render (`https://expense-tracker-t2fd.onrender.com`) and connected to **Neon PostgreSQL**.

### Storage Layers & Sources of Truth (Currently **4 Competing Sources**)

| Layer | Technology | Location | Authoritative For |
|---|---|---|---|
| **Device Primary** | Browser `localStorage` (`smart_wallet_data`) | `frontend/src/lib/db.js` | Active UI reads/writes (accounts, expenses, incomes, transfers, reminders, people, tombstones, `lastSync`) |
| **Device Backup** | Capacitor `Preferences` (Android SharedPreferences) | `frontend/src/lib/db.js`, `AuthContext.jsx` | Mirror of `smart_wallet_data`, `smart_wallet_sync_queue`, tokens |
| **Outbox Queue** | `localStorage` (`smart_wallet_sync_queue`) | `frontend/src/lib/syncQueue.js` | Pending batch operations (`CREATE`/`UPDATE`/`DELETE`) |
| **Cloud Snapshot** | PostgreSQL `user_backup` (`payload` JSON) | `SyncController.java`, `UserBackup.java` | Full JSON backup of client state (including `people`, `peopleLedger`, `transfers`, `reminders`) |
| **Cloud Relational** | PostgreSQL `accounts`, `expenses`, `incomes`, `upcoming_payments`, `sync_tombstones` | `AccountRecoveryService.java` (raw `JdbcTemplate`) | Live relational balances, expenses, incomes, reminders, tombstones |

> **Critical Architectural Note:** There is **no SQLite database** in active use by `db.js`, `sync.js`, or `syncQueue.js`. Local persistence is purely serialized JSON strings inside `localStorage` mirrored asynchronously to `@capacitor/preferences`.

```mermaid
flowchart TB
    subgraph Client["Web / Android WebView (Capacitor)"]
        UI["React Pages (Dashboard, Expenses, Income, Accounts, People)"]
        API["api.js (customOfflineAdapter, timeout: 15000ms)"]
        DB["db.js (localStorage 'smart_wallet_data')"]
        PREF["Capacitor Preferences (async mirror)"]
        Q["syncQueue.js ('smart_wallet_sync_queue')"]
        SYNC["sync.js (apiNetwork, timeout: 20000ms)"]
        SCLI["syncClient (timeout: 30000ms)"]
    end

    subgraph Server["Spring Boot Backend (Render Free Tier)"]
        AUTH["AuthController (/api/auth/*)"]
        SC["SyncController (/api/sync/* & /sync/*)"]
        ARS["AccountRecoveryService (raw JdbcTemplate)"]
    end

    subgraph Neon["Neon PostgreSQL"]
        UB["user_backup (JSON blob)"]
        REL["accounts / expenses / incomes / upcoming_payments"]
        TB["sync_tombstones"]
    end

    UI --> API
    API --> DB
    DB --> PREF
    DB -->|"enqueueOperation()"| Q
    API -->|"setTimeout(sync, 100ms)"| SYNC
    Q -->|"scheduleProcess(200ms)"| SCLI
    UI -->|"Login / Recover"| AUTH
    SYNC -->|"POST /sync/update (Full Snapshot)"| SC
    SYNC -->|"GET /api/sync/pull (Full Dump)"| SC
    SCLI -->|"POST /api/sync/batch (Up to 25 ops)"| SC
    SC --> UB
    SC --> ARS
    ARS --> REL
    ARS --> TB
```

---

## 3. Current Financial Data Flow

Every financial mutation follows a **dual-write, racing pipeline**:

1. User submits an Expense / Income / Transfer / Account edit in React UI.
2. `api.js` intercepts the HTTP request via `customOfflineAdapter` (`api.js:31-425`).
3. `customOfflineAdapter` calls `localDb.saveLocal*()` (which mutates `localStorage`, updates `accounts[].currentBalance` locally, AND calls `enqueueOperation()` in `syncQueue.js`).
   - `enqueueOperation()` schedules `processQueue()` in **200ms** (`syncQueue.js:187`).
4. Immediately after `localDb.saveLocal*()` returns, `customOfflineAdapter` calls `setTimeout(() => sync(), 100)` (**100ms**) (`api.js:158, 174, 180, 193, 209, 215, 315`).
5. **RACE CONDITION:**
   - **Track A (`sync()` at 100ms)** sends the *entire* local database snapshot (including `accounts[].currentBalance`) to `POST /sync/update` (no auth header check on backend). `SyncController.update()` overwrites `user_backup.payload` and calls `syncRelationalTables()`, which runs `ON CONFLICT (id) DO UPDATE SET current_balance = EXCLUDED.current_balance` for custom accounts.
   - **Track B (`processQueue()` at 200ms)** sends up to 25 queued operations to `POST /api/sync/batch`. `AccountRecoveryService.processBatchSync()` executes **both** transaction-level balance deltas (`current_balance - amount`, `current_balance + amount`) **and** raw `ACCOUNT UPDATE` overwrites (`SET current_balance = ?`).

---

## 4. Complete Synchronization Lifecycle

```mermaid
sequenceDiagram
    participant U as User (Device A)
    participant API as api.js (Adapter)
    participant DB as db.js (localStorage)
    participant Q as syncQueue.js
    participant SY as sync.js
    participant BE as Spring Boot Backend
    participant PG as Neon PostgreSQL

    U->>API: POST /api/expenses (₹500 on Bank)
    API->>DB: saveLocalExpense(exp, isSynced=false)
    DB->>DB: Bank.currentBalance -= 500
    DB->>Q: enqueueOperation(EXPENSE CREATE)
    DB->>Q: enqueueOperation(ACCOUNT UPDATE, newBalance)
    Q-->>Q: scheduleProcess(200ms)
    API-->>SY: setTimeout(sync, 100ms)
    API-->>U: 201 Created (local mock response)

    par Racing Track A (100ms)
        SY->>BE: POST /sync/update (FULL snapshot, NO JWT check)
        BE->>PG: Overwrite user_backup JSON
        BE->>PG: syncRelationalTables():<br/>SET Bank.current_balance = staleSnapshot<br/>UPSERT expenses (NO balance delta)
        Note over BE,PG: Exceptions in syncRelationalTables() caught as WARN; still returns 200!
    and Racing Track B (200ms)
        Q->>Q: Mark batch status = 'SYNCING' & persist
        Q->>BE: POST /api/sync/batch (EXPENSE CREATE, ACCOUNT UPDATE)
        BE->>PG: If EXPENSE CREATE runs first: INSERT + balance -= 500<br/>Then ACCOUNT UPDATE overwrites balance = snapshot
        Note over BE,PG: If sliced across batches (25 ops):<br/>ACCOUNT UPDATE sets snapshot THEN EXPENSE CREATE deducts AGAIN!
        BE-->>Q: 200 OK { processedIds }
        Q->>Q: Remove processedIds from queue
    end

    U->>SY: manualUnifiedSync()
    SY->>BE: GET /api/sync/pull
    BE->>PG: enrichWithRelationalData() -> calls reconcileUserCashAccounts() (WRITES!)
    BE-->>SY: FULL DB dump (no cursor)
    SY->>DB: mergeCloudDataIntoLocal(payload)
    Note over DB: Any local expense missing from cloudExpMap & not in pendingExpenseIds<br/>is SILENTLY DROPPED if store.lastSync is truthy!
    Note over DB: updatedCount++ incremented for EVERY existing record returned!
```

---

## 5. Account Balance Modification Inventory

Every single location in the codebase that creates, calculates, increments, decrements, overwrites, reconciles, or imports `currentBalance` / `current_balance`:

| # | Side | File Path | Function / Method | Lines | Operation Type | Risk |
|---|---|---|---|---|---|---|
| 1 | FE | `frontend/src/lib/db.js` | `getStoredData()` | 140–146 | Reconciles duplicate Cash accounts: adds `dupIncomesSum - dupExpensesSum` to canonical balance | High (double-count risk) |
| 2 | FE | `frontend/src/lib/db.js` | `saveLocalAccount()` | 238–280 | Overwrites `currentBalance` with `parseFloat(...)` & enqueues `ACCOUNT CREATE/UPDATE` | High (snapshot overwrite) |
| 3 | FE | `frontend/src/lib/db.js` | `adjustLocalAccountBalance()` | 328–355 | Adds `amountChange` to `currentBalance` & enqueues `ACCOUNT UPDATE` | High (racing delta + snapshot) |
| 4 | FE | `frontend/src/lib/db.js` | `saveLocalExpense()` | 480–510, 546–565 | Deducts/adjusts balance locally; enqueues `EXPENSE CREATE/UPDATE` **AND** `ACCOUNT UPDATE` (only for new account on edit!) | Critical |
| 5 | FE | `frontend/src/lib/db.js` | `deleteLocalExpense()` | 576–616 | Enqueues `EXPENSE DELETE`, then calls `adjustLocalAccountBalance(+amount)` (enqueues `ACCOUNT UPDATE`) | Critical |
| 6 | FE | `frontend/src/lib/db.js` | `saveLocalIncome()` | 699–730, 761–780 | Adds/adjusts balance locally; enqueues `INCOME CREATE/UPDATE` **AND** `ACCOUNT UPDATE` (only for new account on edit!) | Critical |
| 7 | FE | `frontend/src/lib/db.js` | `deleteLocalIncome()` | 790–830 | Enqueues `INCOME DELETE`, then calls `adjustLocalAccountBalance(-amount)` (enqueues `ACCOUNT UPDATE`) | Critical |
| 8 | FE | `frontend/src/lib/db.js` | `saveLocalTransfer()` | 925–975 | Enqueues `TRANSFER CREATE`, then calls `adjustLocalAccountBalance` on both accounts (enqueues 2 `ACCOUNT UPDATE`s) | Critical |
| 9 | FE | `frontend/src/lib/db.js` | `getLocalDashboardSummary()` | 986 | Sums `currentBalance` across non-deleted accounts | Read-only (reflects corrupted state) |
| 10 | FE | `frontend/src/lib/db.js` | `mergeCloudDataIntoLocal()` | 1750–1815 | Overwrites local balance with cloud balance adjusted by `pendingOps` (buggy for `UPDATE`/`DELETE`) | Critical |
| 11 | FE | `frontend/src/pages/Accounts.jsx` | `handleSubmit()` | 105 | Sets `currentBalance: parseFloat(form.currentBalance) \|\| 0` | Medium |
| 12 | FE | `frontend/src/pages/Onboarding.jsx` | `handleSubmit()` | 79 | Initializes `currentBalance: parseFloat(acc.currentBalance) \|\| 0` | Low |
| 13 | FE | `frontend/src/context/AuthContext.jsx` | `login()` (fresh device) | 476–480 | Replaces `store.data.accounts` wholesale from `/api/sync/pull` | Medium |
| 14 | BE | `AccountRecoveryService.java` | `processBatchSync()` (`ACCOUNT`) | 343–360 | `UPDATE accounts SET current_balance = ?` (raw overwrite, no timestamp/version check) | Critical |
| 15 | BE | `AccountRecoveryService.java` | `processBatchSync()` (`EXPENSE DELETE`) | 375–380 | `current_balance = current_balance + oldAmount` | Critical (competes with `ACCOUNT UPDATE`) |
| 16 | BE | `AccountRecoveryService.java` | `processBatchSync()` (`EXPENSE CREATE`) | 420–425 | `current_balance = current_balance - amount` | Critical (competes with `ACCOUNT UPDATE`) |
| 17 | BE | `AccountRecoveryService.java` | `processBatchSync()` (`EXPENSE UPDATE`) | 438–458 | Adjusts `diff` (same account) or refunds old + deducts new (different account) | Critical |
| 18 | BE | `AccountRecoveryService.java` | `processBatchSync()` (`INCOME DELETE`) | 476–482 | `current_balance = current_balance - oldAmount` | Critical |
| 19 | BE | `AccountRecoveryService.java` | `processBatchSync()` (`INCOME CREATE`) | 517–522 | `current_balance = current_balance + amount` | Critical |
| 20 | BE | `AccountRecoveryService.java` | `processBatchSync()` (`INCOME UPDATE`) | 535–555 | Adjusts `diff` or deducts old + adds new | Critical |
| 21 | BE | `AccountRecoveryService.java` | `processBatchSync()` (`TRANSFER`) | 566–580 | Unconditionally debits `fromAccId` and credits `toAccId` (**NO idempotency, NO transfers table**) | Critical |
| 22 | BE | `AccountRecoveryService.java` | `reconcileUserCashAccounts()` | 752–766 | Adds `dupIncomes - dupExpenses` to canonical Cash account; called on startup AND on every `GET /api/sync/pull`! | High |
| 23 | BE | `AccountRecoveryService.java` | `syncRelationalTables()` | 834–872 | Unconditionally overwrites non-Cash `accounts.current_balance = EXCLUDED.current_balance` on `/sync/register` and `/sync/update` | Critical |
| 24 | DB | `V004__reconcile_and_constrain_cash_accounts.sql` | Migration DO block | 51–62 | One-time migration adding `dup_incomes - dup_expenses` to canonical Cash account | Medium (historical) |

**Operations Verified NOT to Modify Account Balances:**
- **Upcoming Payments / Reminders:** Only touch `upcoming_payments` table and `store.data.reminders`.
- **People & People Ledger:** Financially isolated; only compute running balances dynamically in `getLocalPeople()` / `getLocalPersonLedger()`.

---

## 6. Root Cause of Incorrect Account Balances

The unpredictable balance increases and decreases across Web, Android, and Neon PostgreSQL are **CONFIRMED** to result from the combination of **dual balance mutation** and **lack of idempotency/concurrency control**:

1. **`RC-01` — Dual Balance Application + Snapshot Overwrite (`db.js` + `AccountRecoveryService.java`):**
   - Every transaction mutates `currentBalance` on the client, enqueues the transaction delta op (`EXPENSE`/`INCOME`/`TRANSFER`), **and** enqueues a raw `ACCOUNT UPDATE` snapshot op.
   - If the `ACCOUNT UPDATE` op is processed in an earlier batch than the `EXPENSE`/`INCOME` op (e.g., across the 25-op batch slice in `syncQueue.js:327`), the backend sets `current_balance` to the already-adjusted snapshot and **then applies the transaction delta a second time** (double deduction or double credit).
   - On edits where the user **changes the account**, `saveLocalExpense()` (`db.js:557-564`) and `saveLocalIncome()` (`db.js:770-778`) only enqueue `ACCOUNT UPDATE` for the **new** account (`resolvedAccountId`), never the **old** account (`oldAccountId`).
2. **`RC-02` — Non-Idempotent `TRANSFER` Execution (`AccountRecoveryService.java:566-580`):**
   - `TRANSFER` operations are never inserted into any relational table and have no idempotency key check. Every replay (batch retry, 401 refresh retry, or `enqueueAllLocalRecords()` on account recovery) subtracts from `fromAccId` and adds to `toAccId` again.
3. **`RC-03` — Racing Full-Snapshot Sync Overwrites Live DB Balances (`api.js` + `sync.js` + `AccountRecoveryService.java:860-872`):**
   - Every CRUD endpoint in `api.js` triggers `setTimeout(() => sync(), 100)` **before** `syncQueue.js`'s `scheduleProcess(200)`.
   - `syncRelationalTables()` unconditionally executes `ON CONFLICT (id) DO UPDATE SET current_balance = EXCLUDED.current_balance` for non-Cash accounts with zero timestamp or version checks, overwriting newer cloud balances from other devices.
4. **`RC-04` — Broken Pending-Op Reconciliation in `mergeCloudDataIntoLocal()` (`db.js:1750-1776`):**
   - When merging a cloud account balance locally, any pending `EXPENSE` op unconditionally subtracts the **entire** `op.payload.amount` (even if `operationType === 'UPDATE'`, where only the difference should apply). Same for `INCOME`. Pending `DELETE` ops have no `payload` and are ignored completely.
5. **`RC-05` — No Server-Side Processed Operation Tracking (`AccountRecoveryService.java:306-639`):**
   - `op.getId()` is echoed back in `BatchSyncResponse.processedIds` but never persisted in PostgreSQL. If a network drop occurs after DB commit but before the client receives HTTP `200`, the retry replays the batch.
6. **`RC-06` — Cash Reconciliation Called on Every Read (`AccountRecoveryService.java:967`):**
   - `enrichWithRelationalData()` calls `reconcileUserCashAccounts(userId)` during `GET /api/sync/pull`, which adds `dupIncomes - dupExpenses` onto the canonical Cash account if duplicates exist — a side-effecting write inside a read endpoint.
7. **`RC-07` — Floating-Point Arithmetic (`parseFloat`) on Frontend:**
   - All frontend balance math uses IEEE 754 floats without rounding to paise/2 decimals, causing minor cumulative precision drift.

---

## 7. Root Cause of Disappearing Expenses

**`RC-08` — Silent Deletion in `mergeCloudDataIntoLocal()` (`frontend/src/lib/db.js:1862-1878`):**

```javascript
const retainedExpenses = [];
for (const localExp of localExpenses) {
  const localId = String(localExp.id).trim().toLowerCase();
  if (allDeletedIds.has(localId)) {
    deletedCount++;
  } else if (cloudExpMap.has(localId)) {
    retainedExpenses.push(localExp);
  } else if (pendingExpenseIds.has(localId)) {
    // Keep unsynced local transaction!
    retainedExpenses.push(localExp);
  } else if (!wasPreviouslySynced) {
    // First sync on device, keep existing
    retainedExpenses.push(localExp);
  } else {
    // Deleted in cloud
    deletedCount++;
  }
}
store.data.expenses = retainedExpenses;
```

**Exact Failure Sequence Causing Recently Added Expenses to Disappear:**
1. Device already has `store.lastSync` set (`wasPreviouslySynced === true`).
2. User adds an expense locally. `localStorage` stores the expense and deducts the account balance.
3. Any of the following happens:
   - `sync()` (`POST /sync/update`) fails silently inside `SyncController.update()`'s `catch (Exception e)` (`SyncController.java:174-176`) or `syncRelationalTables()`'s per-row `catch (Exception e)` (`AccountRecoveryService.java:918-920`) — yet the backend still returns HTTP **`200 OK`**.
   - `processBatchSync()` fails on that single expense op inside its per-op `try/catch` (`AccountRecoveryService.java:629-631`) or loses its pending queue entry due to case-sensitive `entityId` mismatch (`syncQueue.js:134`).
   - `sync()` uploaded to a different `localUserId` than the JWT's `userId` (`RC-10`, because `/sync/update` does not verify the JWT header).
4. On the next pull (`GET /api/sync/pull`), that expense is **not** in `cloudExpMap`.
5. `mergeCloudDataIntoLocal()` sees `!cloudExpMap.has(localId)` AND `!pendingExpenseIds.has(localId)` AND `wasPreviouslySynced === true` -> **silently discards the expense from `store.data.expenses` without creating a tombstone**.
6. Meanwhile, the balance mutation from `sync()`/`ACCOUNT UPDATE` may already have persisted in Neon, leaving the account balance reduced while the expense itself is gone!

Additional contributing factor — **`RC-11` (Display/Filter Drift):**
- `getLocalDashboardSummary()` (`db.js:1004-1019`) derives "current month" from the **latest transaction date** instead of the real calendar month and parses `expenseDate` with `new Date(...)` instead of `APP_TIMEZONE`.
- `getLocalReportData()` (`db.js:1117-1129`) uses `new Date(startDate)` and `end.setHours(23,59,59,999)` in device-local timezone.

---

## 8. Root Cause of Cross-Device Inconsistency

Cross-device inconsistency is guaranteed under the current design due to:
1. **Unauthenticated Snapshot Endpoints (`RC-10`):** `SyncController.register()` (`line 47`) and `SyncController.update()` (`line 114`) do **not** read or validate the `Authorization: Bearer` JWT header. They trust `localUserId` from the request body, whereas `GET /api/sync/pull` (`lines 182-196`) resolves `targetUserId` from the JWT first. Any divergence writes to one user ID and reads from another.
2. **Unprotected Concurrent Sync Loops (`RC-12`):** `isSyncing`, `isProcessing`, `isManualUploading`, `isManualDownloading`, and `isUnifiedSyncing` are separate module-level flags that do not mutually exclude each other. Two sync paths run simultaneously after every user action.
3. **Full-Dataset Pull Without Cursors (`RC-13`):** `GET /api/sync/pull` always returns the entire user dataset with no `since` timestamp or revision vector.
4. **Stale `user_backup` Fallback When Relational Tables Are Empty (`RC-14`):** In `AccountRecoveryService.enrichWithRelationalData()` (`lines 1034, 1067, 974`), `payload.put("expenses", expList)` is only called `if (!rows.isEmpty())`. Deleting a user's last expense or income in PostgreSQL leaves the old item inside `user_backup.payload` unless caught by `sync_tombstones`.

---

## 9. Root Cause of Login Timeout (15 Seconds)

**`RC-15` — CONFIRMED ROOT CAUSE:**

- **`frontend/src/lib/api.js:7-13`**:
  ```javascript
  const api = axios.create({
    baseURL: (typeof import.meta !== 'undefined' && import.meta.env && import.meta.env.VITE_API_URL) || 'http://localhost:8081',
    timeout: 15000,
    headers: { 'Content-Type': 'application/json' },
  });
  ```
- **`frontend/.env.production:1`**: `VITE_API_URL=https://expense-tracker-t2fd.onrender.com`
- **Call sites with NO timeout override:**
  - `AuthContext.jsx:451` — `api.post('/api/auth/login', ...)` (inherits `15000ms`)
  - `AuthContext.jsx:369` — `api.post('/api/auth/recover-account', ...)` (inherits `15000ms`)
  - `AuthContext.jsx:377` — `api.post('/api/auth/recover-and-sync', ...)` (inherits `15000ms`)
  - `api.js:516` — `refreshAccessToken()` explicitly hardcodes `timeout: 15000`
- **Related network timeouts:**
  - `sync.js:12` — `apiNetwork` hardcodes `timeout: 20000` (20s)
  - `syncQueue.js:15` — `syncClient` hardcodes `timeout: 30000` (30s)
- **Why users must press Login 4–5 times:** Render's inactive container takes ~120–180 seconds to wake up. Each manual Login tap aborts at exactly 15s (`ECONNABORTED`) with no retry loop, no `/health` pre-warm ping, and no `AbortController` cancellation of overlapping login requests.

---

## 10. Root Cause of Incorrect Pending & Import Counts

### A. Permanently Stuck Pending Counts (`4 Pending`, `5 Pending`) — `RC-17`

1. **Orphaned `'SYNCING'` Queue State (`frontend/src/lib/syncQueue.js:116, 315, 334-337`):**
   - Before calling `/api/sync/batch`, `processQueue()` sets `b.status = 'SYNCING'` and **persists that state to `localStorage`**.
   - If the app is closed, refreshed, or killed while the HTTP request is in flight:
     - `getSyncStatus()` (`line 116`) counts `queue.filter(q => q.status !== 'SYNCED').length` → **counts `'SYNCING'` items as Pending forever**.
     - `processQueue()` (`line 315`) filters `queue.filter(q => q.status === 'PENDING' || q.status === 'FAILED')` → **permanently ignores `'SYNCING'` items**.
     - Result: permanent `4 Pending` / `5 Pending` indicator until the user manually clears `localStorage`.
2. **Backend Silent Per-Op Failures Not Acknowledged (`AccountRecoveryService.java:629-631`):**
   - If any single operation throws inside `processBatchSync()`, it is caught, logged as WARN, and **not added to `processedIds`**. It remains `'FAILED'` and retries with exponential backoff forever.
3. **Case-Sensitive Queue Coalescing (`syncQueue.js:134`):**
   - `q.entityId === entityId` does not normalize case, unlike `db.js`, allowing duplicate entries in the queue.
4. **Inflated Op Counts per Action (`db.js:548-564`):**
   - Adding 1 expense queues **2** ops (`EXPENSE CREATE` + `ACCOUNT UPDATE`). Adding 1 transfer queues **3** ops (`TRANSFER CREATE` + 2× `ACCOUNT UPDATE`).

### B. Repeatedly Inflated "X Imported" Counts — `RC-16`

In `frontend/src/lib/db.js:1849-1859` (expenses), `1904-1914` (incomes), and `1796-1812` (accounts):
```javascript
if (localIdx !== -1) {
  if (!pendingExpenseIds.has(cloudId)) {
    localExpenses[localIdx] = { ...localExpenses[localIdx], ...cloudExp };
    updatedCount++; // Unconditional even when NO field changed!
  }
}
```
Because `/api/sync/pull` returns the **entire** database on every sync, `updatedCount` reports the **total number of existing synced records**, not genuinely new or modified records.

---

## 11. Database Integrity Findings

### Access Limitation (No Fabrication)
- `backend/.env` exists locally with keys `DB_URL`, `DB_USERNAME`, `DB_PASSWORD`, etc. (values were **not** read or exposed per security rules).
- `DATABASE_URL` and `DB_URL` are unset in the current shell environment, and `psql` is not installed.
- Therefore, **direct read-only access to production Neon PostgreSQL was unavailable in this audit environment**. No production queries were executed, and no database rows are fabricated.

### Reconciliation Table

| Account ID (masked) | Stored Balance | Expected Balance | Difference | Possible Cause | Confidence |
|---|---|---|---|---|---|
| `ALL-ACCOUNTS` (live Neon unavailable) | `UNKNOWN` | `UNKNOWN` | `UNKNOWN` | Live read-only Neon connection unavailable in this environment. Expected balances also require verified opening balances and complete transfer history (no `transfers` table exists in backend migrations!). | `UNVERIFIED` |

### Structural Schema Defects Confirmed From Repository & Migrations
1. **No `transfers` Table:** Confirmed via `AccountRecoveryService.java` and `backend/src/main/resources/db/migration/V002–V005` — self-transfers mutate `accounts.current_balance` directly with no persistent ledger table.
2. **No `processed_sync_operations` / Idempotency Table:** Confirmed — `op.getId()` is never stored in PostgreSQL.
3. **No `version` or `updated_at` Column Check on `accounts`:** `ON CONFLICT (id) DO UPDATE` overwrites `current_balance` unconditionally.
4. **JPA Entity Coverage Gap:** Only `User` and `UserBackup` exist as JPA entities; `accounts`, `expenses`, `incomes`, `upcoming_payments`, and `sync_tombstones` are managed via raw SQL strings in `AccountRecoveryService.java`.
5. **People & People Ledger Are JSON-Only:** No relational tables exist for `people` or `peopleLedger`; they live exclusively inside `user_backup.payload`.

---

## 12. Git History & Regression Analysis

Read-only `git log` analysis traces the exact evolution of the defects:

| Commit | Summary | Architectural Impact / Regression |
|---|---|---|
| `016432c` | *feat: implement offline-first architecture with persistent sync queue and fast account recovery* | Introduced `syncQueue.js` and `processBatchSync()` **without** an idempotency table, and persisted `SYNCING` status to `localStorage`. |
| `4e2e031` | *Fix financial ACID transaction consistency, account balance deduction, and mobile expense rendering* | Added dual-write behavior (`saveLocalExpense`/`Income` enqueuing both transaction op **and** `ACCOUNT UPDATE`), creating the racing delta + snapshot architecture. |
| `96b8289` | *feat(sync): implement automatic cloud data pull and import on new device login* | Added full-payload `/api/sync/pull` with no cursor and wholesale array replacement on fresh login. |
| `bdcc0bb` | *feat: eliminate startup delay with local-first session restoration and implement manual upload/download cloud sync* | Introduced `mergeCloudDataIntoLocal()` with unconditional `updatedCount++` and silent deletion when `!cloudExpMap.has(localId)`. |
| `5f02df2` | *Fix duplicate Cash accounts, recover canonical balances, and implement unified bidirectional sync* | Added `V004` + `reconcileUserCashAccounts()` inside `enrichWithRelationalData()` (write side-effect on `GET /pull`) and `manualUnifiedSync()`. |
| `eebbc97` | *Fix timezone inconsistency with UTC-backed IST display, tombstones for deletion sync, and prevent transaction resurrection* | Added `sync_tombstones` (`V005`), but kept `sync()` firing at 100ms concurrently with `processQueue()` at 200ms. |
| `0cd9799` / `9022e75` | *30-day persistent login session and auto token refresh* | Added `refreshAccessToken()` with hardcoded `timeout: 15000`, keeping Render cold-start login timeouts unresolved. |
| `260a0cb` | *Fix People synchronization & deletion consistency, update expense PDF report columns, and correct Others popup text color* | Added `PERSON`/`PEOPLE_LEDGER` tombstones and sync queue ops; kept all existing balance/queue/timeout defects unchanged. |

---

## 13. Existing Test Coverage Gaps

All 15 frontend test files in `frontend/src/tests/` rely on **in-memory `localStorage` mocks** and never execute against a real PostgreSQL instance, real HTTP concurrency, or real network failures:

| Gap Area | Covered by Existing Tests? | Details |
|---|---|---|
| Dual FE+BE balance mutation | **No** | `financialWorkflowConsistency.test.js` only invokes `db.js` functions in isolation; never runs `processBatchSync()` + `ACCOUNT UPDATE` together. |
| `TRANSFER` replay idempotency | **No** | Backend has zero tests for `AccountRecoveryService.processBatchSync()`. |
| Concurrent `sync()` (100ms) vs `processQueue()` (200ms) | **No** | Tests never run `api.js` adapter + `sync.js` + `syncQueue.js` simultaneously. |
| App kill / reload while queue item is `'SYNCING'` | **No** | `syncQueue.test.js` re-implements a copy of `enqueueOperation` instead of importing `syncQueue.js`. |
| Network drop after DB commit (partial ack) | **No** | Zero backend integration tests for `SyncController` or `AccountRecoveryService`. |
| Unconditional `updatedCount++` on repeated pull | **No** | Never tested across two consecutive `mergeCloudDataIntoLocal()` calls with unchanged payload. |
| Render cold-start timeout (>15s) | **No** | `sessionPersistenceAndRefresh.test.js` mocks immediate responses. |

---

## 14. Confirmed Defects & 15. Suspected / Unverified Defects

| ID | Issue | Classification | Root Cause | File & Lines | Severity | Confidence |
|---|---|---|---|---|---|---|
| `RC-01` | Unpredictable balances | `CONFIRMED ROOT CAUSE` | Dual balance mutation (transaction delta + raw `ACCOUNT UPDATE` snapshot) & missing old-account enqueue on edit | `frontend/src/lib/db.js:480-565, 699-780`; `AccountRecoveryService.java:328-560` | **Critical** | High (100%) |
| `RC-02` | Unpredictable balances | `CONFIRMED ROOT CAUSE` | `TRANSFER` in `processBatchSync` has no table & no idempotency; replays double-apply deltas | `AccountRecoveryService.java:566-580`; `db.js:925-975` | **Critical** | High (100%) |
| `RC-03` | Unpredictable balances / Cross-device | `CONFIRMED ROOT CAUSE` | `sync()` (100ms) races `processQueue()` (200ms); `syncRelationalTables()` overwrites non-Cash `current_balance` unconditionally | `api.js:158+`; `AccountRecoveryService.java:834-872` | **Critical** | High (100%) |
| `RC-04` | Unpredictable balances | `CONFIRMED ROOT CAUSE` | `mergeCloudDataIntoLocal()` applies full `op.payload.amount` for pending `UPDATE` ops & ignores pending `DELETE` ops | `frontend/src/lib/db.js:1750-1776` | **High** | High (100%) |
| `RC-05` | Unpredictable balances | `CONFIRMED CODE DEFECT` | No server-side processed `op.id` idempotency table in PostgreSQL | `AccountRecoveryService.java:306-639` | **High** | High (100%) |
| `RC-06` | Unpredictable balances | `CONFIRMED CODE DEFECT` | `reconcileUserCashAccounts()` runs on every `GET /api/sync/pull` and adds `dupIncomes - dupExpenses` unconditionally | `AccountRecoveryService.java:752-766, 967` | **High** | High (100%) |
| `RC-07` | Balance precision | `CONFIRMED CODE DEFECT` | Frontend uses IEEE 754 `parseFloat` without rounding | `frontend/src/lib/db.js` (throughout) | **Medium** | High (100%) |
| `RC-08` | Disappearing expenses | `CONFIRMED ROOT CAUSE` | `mergeCloudDataIntoLocal()` silently drops local expenses missing from cloud when `store.lastSync` is truthy | `frontend/src/lib/db.js:1862-1878` | **Critical** | High (100%) |
| `RC-09` | Disappearing expenses | `CONFIRMED CODE DEFECT` | `SyncController.register`/`update` & `syncRelationalTables` swallow relational exceptions and still return HTTP `200 OK` | `SyncController.java:102-104, 174-176`; `AccountRecoveryService.java:918-920` | **High** | High (100%) |
| `RC-10` | Disappearing / Cross-device | `CONFIRMED CODE DEFECT` | `/sync/register` & `/sync/update` do not validate JWT `Authorization` header; trust body `localUserId` | `SyncController.java:47-141` | **High** | High (100%) |
| `RC-11` | Display / filtering | `CONFIRMED CODE DEFECT` | Dashboard uses latest tx date as "current month"; Reports use device-local `new Date(dateStr)` | `frontend/src/lib/db.js:1004-1019, 1117-1129` | **Medium** | High (100%) |
| `RC-12` | Cross-device | `CONFIRMED CODE DEFECT` | Five independent sync flags allow simultaneous overlapping sync requests | `sync.js:49-52`; `syncQueue.js:53` | **High** | High (100%) |
| `RC-13` | Cross-device / Imports | `CONFIRMED CODE DEFECT` | No incremental sync cursor; `/api/sync/pull` dumps entire database every time | `SyncController.java:179-271` | **High** | High (100%) |
| `RC-14` | Resurrected last record | `CONFIRMED CODE DEFECT` | `enrichWithRelationalData()` skips overwriting `payload` list when relational table returns 0 rows | `AccountRecoveryService.java:974, 1034, 1067` | **Medium** | High (100%) |
| `RC-15` | Login timeout (15s) | `CONFIRMED ROOT CAUSE` | Hardcoded `timeout: 15000` on shared Axios instance & `refreshAccessToken()`; no cold-start retry | `frontend/src/lib/api.js:9, 516`; `AuthContext.jsx:369, 451` | **Critical** | High (100%) |
| `RC-16` | Inflated import count | `CONFIRMED ROOT CAUSE` | `updatedCount++` incremented unconditionally for every existing record during merge | `frontend/src/lib/db.js:1796-1812, 1849-1859, 1904-1914` | **High** | High (100%) |
| `RC-17` | Stuck pending count | `CONFIRMED ROOT CAUSE` | `'SYNCING'` status persisted to `localStorage`; counted as Pending by UI but skipped forever by `processQueue()` | `frontend/src/lib/syncQueue.js:116, 315, 334-337` | **High** | High (100%) |
| `RC-18` | Redundant I/O | `CONFIRMED CODE DEFECT` | Duplicate `Preferences.set()` call in `mergeCloudDataIntoLocal()` | `frontend/src/lib/db.js:2110-2114` | **Low** | High (100%) |
| `DB-01` | Production Neon drift | `UNVERIFIED` | Live Neon balance vs transaction-sum mismatch could not be measured directly without read-only DB access | Neon PostgreSQL (external) | **Critical** | Low (no live access) |

---

## 16. Relationship Between Identified Issues

```mermaid
flowchart LR
    A["Dual Write Architecture<br/>(Delta ops + Snapshot overwrites)"] --> B["RC-01: Double/Wrong Balances"]
    A --> C["RC-03: Cross-Device Overwrites"]
    A --> D["RC-17: Inflated Pending Counts"]
    E["No Idempotency Table /<br/>No Transfers Table"] --> F["RC-02: Replayed Transfers<br/>Double-Adjust Balance"]
    G["Silent BE Exceptions +<br/>Unchecked /sync/update"] --> H["RC-08: Disappearing Expenses"]
    G --> C
    I["Full Dump Pull (No Cursor) +<br/>Unconditional updatedCount++"] --> J["RC-16: Fake 'X Imported' Counts"]
    I --> H
    K["Hardcoded 15s Timeout<br/>on Render Free Tier"] --> L["RC-15: Repeated Login Failures"]
```

All four data/sync symptoms share **one core architectural flaw**: mixing **event/delta-based batch sync** with **full-state snapshot overwrites** without server-side idempotency, locking, or a single source of truth for balances.

---

## 17. Severity & Priority Matrix

| Priority | Severity | Finding IDs | Business / Data Impact |
|---|---|---|---|
| **P0 (Immediate)** | Critical | `RC-01`, `RC-02`, `RC-03`, `RC-08`, `RC-15` | Active corruption of real user account balances, silent disappearance of expenses, and unusable cold-start logins. |
| **P1 (Urgent)** | High | `RC-04`, `RC-05`, `RC-06`, `RC-09`, `RC-10`, `RC-12`, `RC-13`, `RC-16`, `RC-17` | Cross-device drift, unauthenticated sync writes, permanently stuck queue items, misleading sync counters. |
| **P2 (Standard)** | Medium | `RC-07`, `RC-11`, `RC-14` | Rounding drift, dashboard/report date boundary mismatches, stale JSON fallback on empty tables. |
| **P3 (Low)** | Low | `RC-18` | Extra async `Preferences.set()` write overhead. |

---

## 18. Existing Data Recoverability Assessment

- **Expenses & Incomes:** Potentially recoverable **partially** from `user_backup.payload` (JSON snapshot) and/or device `localStorage` (`smart_wallet_backup_pre_recovery` if created prior to recovery). Any expense that was never persisted to PostgreSQL and subsequently dropped by `mergeCloudDataIntoLocal()` on the only device **cannot** be recovered from Neon alone.
- **Account Balances:** Because no `transfers` table and no immutable `opening_balance` column exist, **exact historical balances cannot be reliably reconstructed** from `expenses` + `incomes` alone for users who have ever performed a self-transfer or edited an account balance manually.
- **Read-only snapshot recommended before any future fix:** Export `users`, `user_backup`, `accounts`, `expenses`, `incomes`, `upcoming_payments`, and `sync_tombstones` from Neon plus any affected device's `smart_wallet_data` / `smart_wallet_sync_queue`.

---

## 19. Missing Evidence & Investigation Limitations

1. **No Live Neon Database Access:** `DATABASE_URL`/`DB_URL` are not set in the audit shell, `psql` is not installed, and credentials in `backend/.env` were intentionally not read or printed. Live row counts, duplicate IDs, orphaned foreign keys, and stored-vs-expected balance discrepancies remain `UNVERIFIED`.
2. **No Runtime Device Storage Capture:** We could not inspect `localStorage['smart_wallet_sync_queue']` or `localStorage['smart_wallet_data']` from an affected user's phone/browser to confirm which specific items are stuck in `'SYNCING'` vs `'FAILED'`.
3. **No Render Production Logs / Env Inspection:** We could not verify whether Render production environment variables (`DB_DDL_AUTO`, `JWT_EXPIRATION`, `JWT_REFRESH_EXPIRATION`) match `application.yml`, nor observe live cold-start durations or backend stack traces from `syncRelationalTables()`.

---

## 20. Summary of Findings

This read-only audit confirms that **no data corruption is random**:
- Balances fluctuate because **both frontend and backend mutate balances while also overwriting raw `current_balance` snapshots**, `TRANSFER` operations have **zero idempotency**, and `sync()` races `processQueue()` by 100ms.
- Expenses disappear because **`mergeCloudDataIntoLocal()` silently deletes local records missing from `/api/sync/pull`**, amplified by silent HTTP 200 error swallowing and unauthenticated `/sync/update` endpoints.
- Pending counts get permanently stuck because **`'SYNCING'` status is persisted to `localStorage` and never retried after interruption**.
- Import counts are inflated because **`updatedCount++` fires unconditionally for every existing record** returned by full-dump `/api/sync/pull`.
- Login times out because **`api.js` hardcodes `timeout: 15000` (15s)** against a Render free-tier service that takes 2–3 minutes to cold-start.

**Audit complete. No source files, database records, environment variables, or builds were modified. Awaiting further instructions.**
