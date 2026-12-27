# Smart Wallet – Production Release Report

**Date:** 2026-12-27  
**Release Commit SHA (`origin/main`):** `c1056b3126d7c1c9de6bc55e1f4f0454aedb9b13` (`260a0cb..c1056b3`)  
**Previous APK Backup:** `smart-wallet-v1.0.10-backup.apk` (preserved untouched)  
**Final Release APK:** `smart-wallet.apk` (**`v1.0.11`**, `versionCode 11`)

---

## 1. Implementation Changes (14 Clean Release Files Committed)

**Backend:**
- `backend/src/main/java/com/expensetracker/controller/SyncController.java` — Enforces JWT auth on `/batch`, `/register`, `/update`, `/pull`; legacy snapshot endpoints persist JSON backup only and cannot overwrite relational balances.
- `backend/src/main/java/com/expensetracker/dto/BatchSyncResponse.java` — Added `rejectedIds`.
- `backend/src/main/java/com/expensetracker/service/AccountRecoveryService.java` — Durable `processed_sync_operations` idempotency, relational `transfers` ledger with `ON CONFLICT DO NOTHING`, strict `accountBelongsToUser()`, `manualBalanceAdjustment` gate on `ACCOUNT UPDATE`, `BigDecimal` scale-2 `HALF_UP`, read-only `GET /api/sync/pull` (removed `reconcileUserCashAccounts()` mutation side effects).
- `backend/src/main/resources/db/migration/V006__add_processed_sync_operations_and_transfers.sql` — Additive migration + metadata-only historical transfer backfill + non-destructive rollback instructions.
- `backend/src/test/java/com/expensetracker/service/SyncStabilizationIntegrationTest.java` — Backend stabilization test suite.

**Frontend & Android:**
- `frontend/src/lib/db.js` — Single authoritative operation-based writes, sign-aware `roundMoney()`, non-destructive merge, and **auditable manual balance correction metadata** (`manualBalanceAdjustment: true`, `previousBalance`, `adjustmentAmount`, `adjustedAt`) without creating artificial income/expense transactions or affecting reports.
- `frontend/src/lib/syncQueue.js` — Queue `schemaVersion: 2`, case-insensitive `entityId` coalescing, cross-tab `storage` listener, and **safe quarantine of ALL pre-v2 `PENDING`, `FAILED`, and `SYNCING` operations to `NEEDS_REVIEW`**.
- `frontend/src/lib/sync.js` — Single `activeSyncPromise` lock and accurate `All data is already up to date.` reporting.
- `frontend/src/lib/api.js` — Removed racing post-CRUD sync timers; added `authRequestWithColdStartRetry()` with **195s overall deadline** (`maxTotalWaitMs = 195000`, `maxAttempts = 25`, `attemptTimeoutMs = 45000`, abortable backoff, no retry on `400–499`, global timeout preserved at `15000 ms`).
- `frontend/src/context/AuthContext.jsx` & `frontend/src/pages/Login.jsx` — Wired cold-start retry status and cancel button.
- `frontend/src/components/SyncStatusIndicator.jsx` — Displays accurate `Review (N)`, `Failed (N)`, `N Pending`, `Syncing...`, `Offline`, and `Synced` states.
- `frontend/src/tests/stabilizationSuite.test.js` — Frontend stabilization tests (all passed).
- `frontend/android/app/build.gradle` — Bumped `versionCode 10 → 11` and `versionName "1.0.10" → "1.0.11"`.

*(Strictly excluded from commit: `backend/.env`, logs, CSVs, audit exports, and APKs.)*

---

## 2. Production Database Migration (`V006`) — **COMPLETED**

Executed atomically inside a single transaction with an automatic hard rollback guard on **Neon PostgreSQL 18.7 (`neondb`)**:

| Metric | Before V006 | After V006 |
|---|---:|---:|
| Total `SUM(accounts.current_balance)` | **`₹140,562.17`** | **`₹140,562.17`** *(exact match)* |
| `users` | `9` | `9` |
| `accounts` | `16` | `16` |
| `expenses` | `427` | `427` |
| `incomes` | `116` | `116` |
| `sync_tombstones` | `75` | `75` |
| `user_backup` | `6` | `6` |
| **`transfers` (new)** | — | **`13`** *(valid metadata backfilled; 13 orphaned safely preserved in `user_backup` only)* |
| **`processed_sync_operations` (new)** | — | **`0`** |

- The 70 intentional expense deletions were **not** restored.
- No existing real user's balance was automatically modified.

---

## 3. Financial Consistency Guarantees & Manual Balance Correction

- Every expense/income/transfer affects its account balance **exactly once** via operation-based sync with durable `processed_sync_operations` idempotency.
- Repeated synchronization (50× tested on PG17.6), retries, app restarts, and stale `/api/sync/update` snapshots produce **zero** balance drift.
- Missing cloud records never delete local transactions; only explicit tombstones propagate deletions.
- **Manual Balance Correction (for testers):** Editing an account balance sets `manualBalanceAdjustment: true`, records `previousBalance`, `adjustmentAmount`, and `adjustedAt`, updates locally immediately, does **not** create artificial income/expense rows, and synchronizes authoritatively. Routine account renames do not alter balances; Cash remains locked against deletion/renaming.

---

## 4. Verification Summary

- **Real PostgreSQL 17.6 + Spring Boot 3.5.14 E2E Suite:** Passed all 8 two-client steps (`₹25,465` → `₹24,965` → `₹25,965` → `₹25,965` → `₹25,965` → 50× pulls unchanged → `₹26,465` → stale snapshot rejected), 10× concurrent duplicate ops, reused `opId` tampering, cross-account move/edit, cross-user attack rejection, bulk 70 intentional deletes + replay, concurrent multi-device expenses, and failed transfer rollback (`processed_sync_operations = 225`).
- **Orphaned Historical Transfer Safety (PG17):** Rejected (`rejectedIds` returned); legacy balances untouched (`Bank=1500.00, Cash=500.00`).
- **Frontend Regression Suites:** All 4 passed (`stabilizationSuite`, `timezoneAndDeletionSync`, `peopleSyncAndPdfReport`, `cashDeduplicationAndUnifiedSync`).
- **Real 180-Second Cold-Start HTTP Test:** Passed on attempt `22` at **`191.6s`** with a single Login press against immediate `502`/`503` + `5s`-delayed responses.
- **Offline In-Place Android Upgrade (`Medium_Phone_API_36.1` / Android 36.1):** `adb install -r` succeeded with `firstInstallTime` preserved and `0` crashes offline.

---

## 5. GitHub, Render & Vercel Deployment Status

| Service | Status | Notes |
|---|---|---|
| **GitHub (`origin/main`)** | **PUSHED** | Commit `c1056b3126d7c1c9de6bc55e1f4f0454aedb9b13` (`260a0cb..c1056b3`) |
| **Neon PostgreSQL 18.7** | **MIGRATED (`V006`)** | `balanceSum=₹140,562.17` exact match; `transfers=13`, `processed_sync_operations=0` |
| **Render Backend** | **DEPLOYING / VERIFY** | `/api/health` returned `{"database":"UP","status":"UP"}`, but unauthenticated `GET /api/sync/pull` returned `HTTP 404` and `POST /api/sync/batch` returned `HTTP 400` during immediate post-push probe — indicating the **new `c1056b3` build is still deploying** (once live, both will return `HTTP 401` without JWT). |
| **Vercel Frontend** | **AUTO-DEPLOY TRIGGERED** | Triggered by push to `main`; confirm latest build `c1056b3` in Vercel dashboard. |

---

## 6. Final Release APK Details

| Property | Value |
|---|---|
| **Final APK Path** | `D:\study\GitHub\Smart-Wallet-App\smart-wallet.apk` |
| **Backup (v1.0.10) Path** | `D:\study\GitHub\Smart-Wallet-App\smart-wallet-v1.0.10-backup.apk` (`16,619,720 bytes`, SHA-256 `53FA82BEFB981324DBC9D465BA7BEC18A889321DFF01ADADE88BA4EF58D82289`) |
| **Package / Version** | `com.smartwallet.app` — **`versionName=1.0.11`**, **`versionCode=11`** |
| **File Size** | `16,567,560 bytes` |
| **Build Timestamp** | `27-12-2026 14:57:15` |
| **APK SHA-256** | `D2877B00D36C47ED08BF2E90EE6FD91DC76A4B69EEE7559DDEF215B76320881B` |
| **Embedded JS Bundle** | `index-OCfZYoZL.js` (`1,676.21 kB`, SHA-256 `DF815722F5AE110A1308C01E08903F5496F9BDB75B5658E6111DCFE3B4463D99` — exact match to `frontend/dist/`) |
| **Signer SHA-256** | `4e6b5a3822f807b4081e531b3ada43f40215e0928447d86583d39ca4f76441bd` (identical to v1.0.10 — in-place upgrade compatible) |
| **Bundled API URL** | `https://expense-tracker-t2fd.onrender.com` |
| **Confirmed Bundle Signatures** | `NEEDS_REVIEW`, `All data is already up to date.`, `195e3`, `adjustmentAmount`, `previousBalance`, `manualBalanceAdjustment`, `schemaVersion`, `expense-tracker-t2fd.onrender.com` (**all `True`**) |

---

## 7. Remaining Post-Push Checks for Testers

1. **Wait for Render to finish deploying `c1056b3`** (confirm `POST /api/sync/batch` without JWT returns `HTTP 401`, and Render logs show `hasProcessedOps=true, hasTransfers=true`).
2. **Confirm Vercel finished deploying `c1056b3`.**
3. **Install `smart-wallet.apk` (v1.0.11)** in-place over v1.0.10 (do **not** uninstall).
4. **Have testers manually correct their balances once** (e.g., Cash, Canara, IOB) after checking any `Review (N)` indicator for quarantined legacy operations.
5. **Non-Destructive Rollback:** Revert Render/Vercel if ever needed, and **never `DROP TABLE transfers` or `DROP TABLE processed_sync_operations`** once post-V006 traffic has committed.
