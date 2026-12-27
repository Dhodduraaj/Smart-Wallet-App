# Smart Wallet – Final Integration Verification & Release Readiness Report

**Date:** 2026-12-27  
**Branch / Working Tree:** Uncommitted stabilization changes (no commit, push, deploy, or production mutation performed)  
**Final Verdict:** **NOT READY – REMAINING BLOCKERS**

> [!IMPORTANT]
> Production rollout is **blocked** until real-PostgreSQL **write** integration tests (isolated Neon branch, Docker Postgres, or local PG17 with credentials) and a physical/emulator Android upgrade smoke test are executed. No production data, balances, or migrations were modified during this verification.

---

## 1. Real PostgreSQL Environment Details

| Environment | Version / Access | Purpose | Status |
|---|---|---|---|
| **Local PostgreSQL 17** (`postgresql-x64-17`) | Running on `localhost:5432` | Intended isolated write test target | **Unavailable** (`fe_sendauth: no password supplied`) |
| **Docker Desktop** | CLI installed | Intended Testcontainers / PG container | **Unavailable** (daemon not running) |
| **Production Neon PostgreSQL** (`neondb`) | PostgreSQL **18.7** via JDBC (`postgresql-42.7.11.jar`) | **Strictly read-only** schema & V006 backfill dry-run (`ROLLBACK`) | **Verified (Read-Only)** |
| **Backend H2 Integration Suite** | H2 in-memory | Service-level integration tests (`SyncStabilizationIntegrationTest`) | **Passed (21/21 Maven tests)** — *not a substitute for real PG write tests* |

**Current Production Schema (Read-Only Inspection):**
- 9 public tables: `accounts` (16), `expenses` (427), `incomes` (116), `sync_tombstones` (75), `user_backup` (6), `users` (9), `upcoming_payments` (0), `daily_reminder_configs` (0), `user_fcm_tokens` (0).
- Missing (pending V006): `transfers`, `processed_sync_operations`.
- Triggers: None.
- Render backend health check: `https://expense-tracker-t2fd.onrender.com/api/health` → `{"database":"UP","status":"UP"}`.

---

## 2. V006 Migration & Historical Transfer Backfill Verification

File: [`V006__add_processed_sync_operations_and_transfers.sql`](file:///d:/study/GitHub/Smart-Wallet-App/backend/src/main/resources/db/migration/V006__add_processed_sync_operations_and_transfers.sql)

- **Additive & Non-Destructive:** Creates `processed_sync_operations` (PK `operation_id`, indexed on `(user_id, created_at DESC)`) and `transfers` (PK `id`, FKs to `users(id)` and `accounts(id)`, `CHECK (amount > 0)`), and performs a **metadata-only** backfill from `user_backup` JSONB with `ON CONFLICT (id) DO NOTHING`. Zero balance columns are touched.
- **Read-Only Dry-Run on Production Neon PostgreSQL 18.7** (`VerifyV006BackfillReadOnly.java`, executed inside a rolled-back read-only transaction):
  - Total raw JSON transfers in `user_backup`: **26**
  - Valid transfers matched by V006 backfill: **13** (distinct users covered: **4**)
  - Excluded (orphaned / invalid UUID / same-account / non-positive amount): **13**
  - SQL syntax, `jsonb_array_elements`, regex UUID validation, and join predicates executed cleanly on PostgreSQL 18.7.

> [!WARNING]
> **13 of 26** raw JSON transfers in `user_backup` are excluded by the V006 backfill filter (orphaned account references, invalid IDs, or same-account entries). These are **not** deleted from `user_backup`, so they remain available for manual reconciliation review without risking FK failures or double-counting during migration.

---

## 3. Verification Matrix (Strictly Classified)

| Area | Verification Method | Result |
|---|---|---|
| **50 repeated unchanged pulls (no fake updates, stable balances)** | Frontend stabilization suite (`stabilizationSuite.test.js`) | **PASS** |
| **Incomplete cloud response preserves local expense** | Frontend stabilization suite (`stabilizationSuite.test.js`) | **PASS** |
| **No competing `ACCOUNT UPDATE` ops emitted for expenses/transfers** | Frontend stabilization suite (`stabilizationSuite.test.js`) | **PASS** |
| **Pending `EXPENSE UPDATE` exact delta (₹9,450)** | Frontend stabilization suite (`stabilizationSuite.test.js`) | **PASS** |
| **Legacy `SYNCING` quarantined (`NEEDS_REVIEW`); v2 `SYNCING` → `PENDING`** | Frontend stabilization suite (`stabilizationSuite.test.js`) | **PASS** |
| **Financial precision (`roundMoney()` sign-aware 2-decimal `HALF_UP`)** | Frontend stabilization suite (`stabilizationSuite.test.js`) — verified `0.01`, `0.30`, `1.01`, `-1.01`, `999.99`, `100×0.10 = 10` | **PASS** |
| **Cross-tab queue status sync (`storage` event listener in `syncQueue.js`)** | Source inspection & frontend build | **PASS (unit/build)** — *browser multi-tab E2E unverified* |
| **Backend unit & H2 integration suite (idempotency, auth, transfers, recovery)** | Maven (`mvnw.cmd package`, 21 tests) | **PASS (H2)** |
| **Login cold-start retry configuration (`api.js`)** | Static verification (`maxAttempts=4`, `attemptTimeoutMs=45000`, no retry on HTTP `400–499`, `AbortSignal` cancel support, global `timeout: 15000` preserved) | **PASS (config verified)** — *live 180s delay simulation unverified* |
| **V006 historical transfer backfill SQL syntax & row match** | Read-only JDBC dry-run against Neon PG 18.7 | **PASS (Read-Only)** |
| **Frontend production build (`vite build`)** | `npm --prefix frontend run build` (`1.13s`) | **PASS** |
| **Android Capacitor sync + Gradle debug build** | `npx cap sync android && .\gradlew.bat assembleDebug` (`BUILD SUCCESSFUL in 2s`) | **PASS** |
| **Real PostgreSQL write tests (`ON CONFLICT`, locks, concurrency, rollback, 70-delete replay, transfer replay)** | Local PG17 / Docker / Neon branch | **UNVERIFIED (BLOCKER)** |
| **Full end-to-end HTTP tests (two real clients → Spring Boot → PG)** | Live isolated stack | **UNVERIFIED (BLOCKER)** |
| **Android emulator / physical device upgrade & smoke test** | Installing `smart-wallet-stabilization.apk` over `smart-wallet.apk` | **UNVERIFIED (BLOCKER)** |
| **Live Render/Vercel deployed commit SHA parity** | Platform dashboards | **UNVERIFIED** |

---

## 4. Defects Discovered & Corrected in This Pass

1. **`V006__add_processed_sync_operations_and_transfers.sql`:** Added metadata-only historical transfer backfill from `user_backup` JSONB with `ON CONFLICT (id) DO NOTHING`, and replaced destructive `DROP TABLE` rollback guidance with non-destructive rollback instructions.
2. **`frontend/src/lib/db.js` (`roundMoney()`):** Made rounding sign-aware (`sign * Math.round((Math.abs(num) + Number.EPSILON) * 100) / 100`) so negative half-cents (e.g., `-1.005` → `-1.01`) match Java `BigDecimal` `RoundingMode.HALF_UP`.
3. **`frontend/src/lib/syncQueue.js`:** Added `window.addEventListener('storage', ...)` listener so pending/failed/review counts synchronize across browser tabs.

---

## 5. Legacy Queue & Existing-User Upgrade Strategy

- **Queue schema `v2` (`syncQueue.js`):**
  - Legacy `SYNCING` entries (pre-v2, without durable server idempotency guarantees) are **quarantined to `NEEDS_REVIEW`** instead of being blindly replayed.
  - v2 `SYNCING` entries interrupted mid-flight are safely reset to `PENDING` (protected by `processed_sync_operations` server-side idempotency).
  - Case-insensitive `entityId` coalescing prevents duplicate pending entries.
  - `SyncStatusIndicator.jsx` renders accurate states: `Review (N)`, `Failed (N)`, `N Pending`, `Syncing...`, `Offline`, `Synced`.
- **Non-Destructive Merge (`db.js`):**
  - Missing cloud records never delete local transactions; only explicit tombstones propagate deletions.
  - Pending local `CREATE` operations already present in the cloud payload are excluded from balance delta re-application to prevent double-counting.
- **Confirmed Intentional Deletions:** The 70 production `EXPENSE` tombstones (`2026-12-27 08:09–08:11 UTC`, user `3679c2...50f2`) were confirmed intentional by the user and are **not** restored.

---

## 6. Login Cold-Start Handling

- Global Axios timeout remains **`15000 ms`** (unrelated API requests unchanged).
- `authRequestWithColdStartRetry()` in `frontend/src/lib/api.js` provides:
  - `maxAttempts = 4`
  - `attemptTimeoutMs = 45000` (with backoff, accommodates ~3-minute Render cold starts on a single Login click)
  - No retry on HTTP `400–499` (invalid credentials fail immediately)
  - `AbortSignal` cancellation wired to `Login.jsx`
  - Existing 30-day persistent login and instant offline session restoration preserved.

---

## 7. Existing Account Reconciliation (Read-Only Reference)

Target wallet `3679c2...50f2` (Neon PG 18.7 read-only snapshot; **no values hardcoded or modified**):

| Account | DB Balance | `user_backup` Balance | Owner-Reported Reference | Recommended Action |
|---|---:|---:|---:|---|
| **Cash** | ₹465.00 | — | ₹465 | Matches reference; no adjustment needed |
| **Canara Bank** | -₹1,500.00 | — | ₹5,000 | Explicit, auditable `manualBalanceAdjustment` (+₹6,500.00) **only after user review** |
| **IOB** | ₹80,308.54 | ₹80,258.54 | ₹20,000 | Explicit, auditable `manualBalanceAdjustment` (-₹60,308.54) **only after user review** |

---

## 8. Safe Production Rollout & Non-Destructive Rollback Procedure

### Rollout Sequence (Do NOT execute until blockers clear)
1. **Verify Neon backup / branch snapshot** prior to any migration.
2. **Run real-PostgreSQL write tests** against an isolated Neon branch created from production or a local PG17/Docker instance.
3. **Apply `V006`** (`processed_sync_operations`, `transfers`, metadata-only backfill).
4. **Deploy Render backend** and verify `/api/health` + V006 table presence.
5. **Verify legacy APK compatibility** (legacy `/sync/register` and `/sync/update` persist JSON backup only and cannot overwrite relational balances).
6. **Deploy Vercel frontend.**
7. **Install `smart-wallet-stabilization.apk`** in-place over an existing test device; verify upgrade preserves data and quarantines any legacy `SYNCING` ops.
8. **Run post-deploy smoke test** (one small create/edit/delete cycle on a test account, verify two consecutive pulls show `0` updates).
9. **Reconcile Canara / IOB** only via explicit user-confirmed `manualBalanceAdjustment` (never hardcode or auto-adjust).

### Non-Destructive Rollback Policy
> [!CAUTION]
> **DO NOT `DROP TABLE transfers` or `DROP TABLE processed_sync_operations`** after any post-V006 traffic has been committed.

1. Revert Render backend and Vercel frontend deployments.
2. Keep `processed_sync_operations` and `transfers` tables intact for auditability and future idempotency.
3. Only drop those tables if **zero** post-V006 operations have been committed.

---

## 9. Modified Files Summary

**Modified:**
- `backend/src/main/java/com/expensetracker/controller/SyncController.java`
- `backend/src/main/java/com/expensetracker/dto/BatchSyncResponse.java`
- `backend/src/main/java/com/expensetracker/service/AccountRecoveryService.java`
- `frontend/src/components/SyncStatusIndicator.jsx`
- `frontend/src/context/AuthContext.jsx`
- `frontend/src/lib/api.js`
- `frontend/src/lib/db.js`
- `frontend/src/lib/sync.js`
- `frontend/src/lib/syncQueue.js`
- `frontend/src/pages/Login.jsx`

**Added (untracked):**
- `backend/src/main/resources/db/migration/V006__add_processed_sync_operations_and_transfers.sql`
- `backend/src/test/java/com/expensetracker/service/` (`SyncStabilizationIntegrationTest`)
- `frontend/src/tests/stabilizationSuite.test.js`
- `smart-wallet-stabilization.apk`
- Audit reports under `docs/` (`ACCOUNT_RECONCILIATION_REPORT.csv`, `DATABASE_DISCREPANCY_REPORT.md`, `FINANCIAL_INVARIANT_RESULTS.md`, `SMART_WALLET_PRODUCTION_FORENSIC_AUDIT.md`, `SMART_WALLET_ROOT_CAUSE_AUDIT.md`, `SMART_WALLET_STABILIZATION_REPORT.md`, `SYNC_EXECUTION_TRACE.md`)

---

## 10. Candidate APK Details

| Property | Original (`smart-wallet.apk` — Preserved) | Candidate (`smart-wallet-stabilization.apk`) |
|---|---|---|
| **Path** | `D:\study\GitHub\Smart-Wallet-App\smart-wallet.apk` | `D:\study\GitHub\Smart-Wallet-App\smart-wallet-stabilization.apk` |
| **File Size** | `16,619,720 bytes` | `16,619,720 bytes` |
| **Build Timestamp** | `25-11-2026 10:54:38` | `27-12-2026 14:21:03` |
| **SHA-256** | `53FA82BEFB981324DBC9D465BA7BEC18A889321DFF01ADADE88BA4EF58D82289` | `D388487F801B4F3C785C6F29F336A3BB8569789FEAAE62400052F35C22D61087` |
| **Package / Version** | `com.smartwallet.app` (`1.0.10`, `versionCode 10`) | `com.smartwallet.app` (`1.0.10`, `versionCode 10`) |
| **Build Type** | Debug | Debug |
| **Signer DN** | `C=US, O=Android, CN=Android Debug` | `C=US, O=Android, CN=Android Debug` |
| **Signer SHA-256** | `4e6b5a3822f807b4081e531b3ada43f40215e0928447d86583d39ca4f76441bd` | `4e6b5a3822f807b4081e531b3ada43f40215e0928447d86583d39ca4f76441bd` |
| **In-Place Upgrade Compatible** | Baseline | **Yes** (identical signing certificate) |
| **Bundled API Base URL** | `https://expense-tracker-t2fd.onrender.com` | `https://expense-tracker-t2fd.onrender.com` |

---

## 11. Final Conclusion & Remaining Blockers

**Status:** **`NOT READY – REMAINING BLOCKERS`**

The code stabilization, frontend production build, Capacitor sync, candidate APK build (`smart-wallet-stabilization.apk`), and read-only Neon V006 backfill validation are complete. However, the following gates must pass before controlled production rollout:

1. **Real PostgreSQL write integration tests** (isolated Neon branch, Docker PostgreSQL, or local PG17 with credentials) covering V006 DDL execution, `ON CONFLICT` idempotency, concurrent duplicate operation requests, transaction rollbacks, 70-expense bulk deletion replay, and transfer replay.
2. **End-to-end two-client HTTP verification** against the live Spring Boot + PostgreSQL stack (including multi-tab queue sync and cold-start delay simulation).
3. **Android emulator / physical device upgrade test** installing `smart-wallet-stabilization.apk` over `smart-wallet.apk` to confirm zero data loss, legacy queue quarantine, and offline startup.
4. **Review of the 13 excluded raw JSON transfers** in `user_backup` before/after V006 backfill.
5. **Confirm Render/Vercel deployed commit parity** prior to deployment.

*Stopped here for independent review. No commits, pushes, deployments, or production writes were performed.*
