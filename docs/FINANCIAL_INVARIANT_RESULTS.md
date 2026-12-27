# Smart Wallet – Financial Invariant Evaluation Results

All invariants were evaluated against the **unmodified** production codebase (`260a0cb`) via static source verification, read-only Neon PostgreSQL inspection, and isolated runtime reproduction (`ReproAudit.mjs`).

| # | Financial Invariant | Status | Evidence |
|---|---|---|---|
| 1 | Synchronizing without any new financial operation must never change account balances. | **FAIL** | `REPRO A` shows `updatedCount=4` on unchanged pulls; `mergeCloudDataIntoLocal()` overwrites local balances with stale cloud values; `sync()` overwrites non-Cash DB balances with stale device snapshot. |
| 2 | Repeated synchronization of the same operation must produce the same financial result (idempotency). | **FAIL** | `REPRO G` + `AccountRecoveryService.java:566-580`: `TRANSFER` has no table and no `op.id` check; each replay debits/credits again. No `processed_sync_operations` table in Neon. |
| 3 | A transfer between accounts must preserve total wallet balance. | **PASS (local only) / FAIL (concurrent)** | Single-device sequential apply preserves sum, but concurrent `ACCOUNT UPDATE` overwrite on one leg breaks sum preservation. |
| 4 | Total wallet balance may change only through legitimate income, expenses, opening balances, or explicit adjustments. | **FAIL** | `REPRO D`: pending `EXPENSE UPDATE` (₹500→₹550) double-deducts full ₹550 during merge (`mergedBal=18950` vs `19450`). `reconcileUserCashAccounts()` mutates balance during read. |
| 5 | Creating and subsequently deleting an expense must restore the original balance. | **FAIL (under batch split/replay)** | `db.js:598-611` enqueues both `EXPENSE DELETE` and `ACCOUNT UPDATE`; out-of-order batch execution double-refunds. |
| 6 | Editing an amount must apply only the correct financial difference. | **FAIL** | `REPRO D` (pending `EXPENSE UPDATE` subtracts full amount on merge) and `REPRO F` (switching accounts omits `ACCOUNT UPDATE` for old account). |
| 7 | Downloading cloud data must not modify server financial balances. | **FAIL** | `AccountRecoveryService.java:967`: `enrichWithRelationalData()` (called by `GET /api/sync/pull`) invokes `reconcileUserCashAccounts(userId)`, which executes `UPDATE accounts` and `DELETE FROM accounts`. |
| 8 | A missing cloud record must not automatically delete a valid local financial transaction. | **FAIL** | `REPRO B` (`db.js:1862-1878`): `local-only-exp` dropped silently (`remainingExpenses=0, deletedCount=1`) when absent from cloud pull and `store.lastSync` is set. |
| 9 | Application restart must not independently change financial state. | **FAIL (queue)** | `REPRO E`: in-flight `'SYNCING'` ops persisted in `localStorage` become permanently orphaned across restart (`pendingCount=4` forever). |
| 10 | Multiple devices must converge to the same financial state after all pending ops are acknowledged. | **FAIL** | Dual writes + unauthenticated `/sync/update` snapshot overwrites + no optimistic locking prevent guaranteed convergence. |
| 11 | A financial operation must never affect another user's accounts. | **FAIL (auth gap)** | `SyncController.register`/`update` (`lines 47-141`) do not validate the JWT `Authorization` header and trust request-body `localUserId`. (No live cross-user rows currently found in Neon.) |
| 12 | A successful acknowledgement must represent a committed operation. | **FAIL** | `SyncController.update()` (`lines 174-176`) catches relational sync exceptions as WARN and still returns HTTP `200 OK`. |
