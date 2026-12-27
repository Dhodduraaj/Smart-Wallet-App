# Smart Wallet – Synchronization Execution Trace

## 1. Dual Racing Pipelines After Every Local Financial Mutation

1. `frontend/src/lib/api.js` (`customOfflineAdapter`) intercepts `POST/PUT/DELETE` for `/api/expenses`, `/api/incomes`, `/api/accounts`, `/api/transfers`.
2. It calls `localDb.saveLocal*()` or `localDb.deleteLocal*()` (`frontend/src/lib/db.js`).
3. `db.js` mutates `localStorage['smart_wallet_data']` (and async-mirrors to `@capacitor/preferences`).
4. `db.js` calls `enqueueOperation()` in `frontend/src/lib/syncQueue.js`:
   - `EXPENSE CREATE/UPDATE` enqueues **2 ops**: `EXPENSE` + `ACCOUNT UPDATE` (only new account on edit — `REPRO F`).
   - `TRANSFER CREATE` enqueues **3 ops**: `TRANSFER` + 2× `ACCOUNT UPDATE` (`REPRO C`).
   - `enqueueOperation()` schedules `processQueue()` at **+200ms** (`syncQueue.js:187`).
5. `api.js` immediately schedules `setTimeout(() => sync(), 100)` at **+100ms**.

## 2. Backend Execution Paths

| Endpoint | Auth Check? | Writes `user_backup`? | Writes Relational Tables? | Balance Mutation |
|---|---|---|---|---|
| `POST /sync/register` | **NO** | Yes (full JSON) | Yes (`syncRelationalTables`, errors swallowed -> `200 OK`) | Overwrites non-Cash `current_balance` |
| `POST /sync/update` | **NO** | Yes (full JSON) | Yes (`syncRelationalTables`, errors swallowed -> `200 OK`) | Overwrites non-Cash `current_balance` |
| `POST /api/sync/batch` | Yes (overrides `userId` if JWT valid) | No | Yes (`processBatchSync`, per-op exceptions swallowed) | Applies deltas **AND** `ACCOUNT UPDATE` overwrites; `TRANSFER` non-idempotent |
| `GET /api/sync/pull` | Optional (JWT -> `userId` param -> `email`) | No | **YES** (calls `reconcileUserCashAccounts`!) | Mutates Cash balance if duplicates exist |

## 3. Critical Queue State Machine Bug (`REPRO E`)

```mermaid
stateDiagram-v2
    [*] --> PENDING: enqueueOperation()
    PENDING --> SYNCING: processQueue() persists to localStorage
    SYNCING --> Removed: 200 OK + id in processedIds
    SYNCING --> FAILED: HTTP error caught in try/catch
    SYNCING --> ORPHANED_FOREVER: App closed / killed / crashed in-flight
    FAILED --> SYNCING: retry backoff
    note right of ORPHANED_FOREVER
      getSyncStatus() counts status !== 'SYNCED' -> Shows "Pending"
      processQueue() only selects PENDING or FAILED -> NEVER RETRIES!
    end note
```

## 4. Exact Mid-Flight Production Capture (`3679c2...50f2`, `2026-12-27`)

- `08:09:22.28 UTC` → `08:11:20.38 UTC`: 69 `EXPENSE` tombstones inserted into `sync_tombstones`.
- `08:11:20.59 UTC`: `user_backup.last_sync` persisted (`jb_acc IOB = 80,258.54`, still contains `73718f...6337` ₹50 *"Tea snacks"*).
- `08:11:21.68 UTC`: 70th `EXPENSE` tombstone (`73718f...6337`) inserted; `DELETE FROM expenses` + `UPDATE accounts SET current_balance = current_balance + 50` committed -> relational `IOB = 80,308.54`.
