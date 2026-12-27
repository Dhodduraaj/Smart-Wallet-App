# Smart Wallet – Pre-Deployment Approval Report

**Date:** 2026-12-27  
**Local HEAD / GitHub `origin/main`:** `260a0cb3a674513fe1adc03b392e13179f916f80` (`main`, stabilization edits uncommitted)  
**Production Safety:** Zero commits, pushes, deployments, production migrations, or production balance writes performed.  
**Final Verdict:** **NOT READY – SPECIFIC REMAINING BLOCKERS** *(all database, migration, backend E2E, 180s cold-start, regression, orphan-transfer, and offline Android in-place upgrade checks are **PASS**; only interactive WebView/browser UI click-through and Render/Vercel dashboard commit parity confirmation remain before deployment).*

---

## 1. Android Emulator In-Place Upgrade Results (`Medium_Phone_API_36.1` / Android 36.1)

Executed on a clean wiped emulator (`emulator-5554`, **network disabled** via `svc wifi disable` and `svc data disable` — `0ms mobile / 0ms wifi` confirmed by Android, preventing any production traffic):

| Step | Observed Result | Status |
|---|---|---|
| Install original `smart-wallet.apk` | `Success` (`versionCode=10`, `versionName=1.0.10`, `firstInstallTime=2026-12-27 14:45:41`) | **PASS** |
| Launch original app offline | Running at `PID 3715` | **PASS** |
| Force-stop & in-place upgrade (`adb install -r smart-wallet-stabilization.apk`) | `Success` (**no uninstall, no wipe, identical signing cert**) | **PASS** |
| Post-upgrade package metadata | `firstInstallTime=2026-12-27 14:45:41` (**preserved**), `lastUpdateTime=2026-12-27 14:45:57` | **PASS** |
| Launch upgraded app immediately offline | Running at `PID 4295`, `ACTIVITY com.smartwallet.app/.MainActivity` | **PASS** |
| Crash / Fatal logcat check (`AndroidRuntime:E *:F`) | **`0` entries** for `com.smartwallet.app` | **PASS** |

*Note:* Interactive UI click-through of seeded WebView `localStorage` data across the upgrade (entering transactions in a live emulator WebView pointing at `10.0.2.2:18082` alongside a live browser) was **not** performed in this headless pass and is listed under remaining manual checks.

---

## 2. Real Website & Android Synchronization Verification

- **Engine-Level & Backend HTTP E2E (Completed & Verified on PG17.6 + Spring Boot 3.5.14):**
  - Full 8-step two-client scenario (`Cash ₹465 / Canara ₹5,000 / IOB ₹20,000` → `₹25,465` → `₹24,965` → `₹25,965` → `₹25,965` → `₹25,965` → 50× pulls unchanged → `₹26,465` → stale snapshot rejected) — **PASS**.
  - Concurrent duplicate op (`10×` parallel), reused `opId` with changed amount, cross-account edit/move, cross-user rejection, bulk 70 intentional deletes + replay with new `opId`s, concurrent multi-device expenses (`₹500 + ₹300`), and failed transfer rollback — **PASS** (`processed_sync_operations = 225`).
- **Frontend Sync Engine & Queue Regression Suites (All 4 Executed & Passed):**
  1. `stabilizationSuite.test.js` — **PASS** (50 unchanged pulls = 0 fake updates, incomplete cloud preserves local, no dual `ACCOUNT UPDATE`, exact delta, legacy `SYNCING` → `NEEDS_REVIEW`, sign-aware `roundMoney()`).
  2. `timezoneAndDeletionSync.test.js` (Scenarios A–G) — **PASS** (0h 0m IST drift, midnight boundary, tombstone anti-resurrection, ₹9,800 convergence).
  3. `peopleSyncAndPdfReport.test.js` — **PASS**.
  4. `cashDeduplicationAndUnifiedSync.test.js` — **PASS** (canonical Cash deduplication, creation idempotency, delete protection, balance update).

---

## 3. Real 180-Second Wall-Clock Cold-Start Test

Executed `scratch/cold_start_180s.mjs` against a real local HTTP server alternating immediate `502`, immediate `503`, and `5s`-delayed `502`/`503` responses for a full **180 seconds**:

- **Outcome:** **`PASS`** — single Login press succeeded on **attempt 22 at `191.6s`** (within `maxTotalWaitMs = 195000`, `maxAttempts = 25`, `attemptTimeoutMs = 45000`).
- **Key Attempt Trace:** `#1 t=0.0s → 502`, `#2 t=2.1s → 503`, `#3 t=6.1s → 502 (5s hold)`, …, `#21 t=178.6s → 502 (5s hold)`, **`#22 t=191.6s → 200 OK`**.
- **Earlier Short-Circuit Checks (Also Passed):** immediate `200` on attempt 1 (`11ms`), invalid `401` credentials with `0` retries, `AbortController` cancel in `510ms`.
- **Live Render Health Check Observed:** `https://expense-tracker-t2fd.onrender.com/api/health` timed out at `10s` (cold-sleeping), confirming why the 195s retry deadline is required in production.

---

## 4. Historical Transfer Safety Verification (PG17)

Executed `scratch/verify_orphan_transfer_safety.mjs` against isolated PostgreSQL 17.6 + Spring Boot 3.5.14:
- Attempted to submit orphaned transfer ID `55555555-5555-5555-5555-555555555555` referencing missing account `99999999-...`:
  - **Response:** `{"status":"FAILED","processedIds":[],"rejectedIds":["c90df6b4-..."],"processedCount":0,"message":"Processed 0 operation(s), rejected 1"}` — **PASS**.
- Legacy user (`1111...`) balances untouched: **`Bank=1500.00, Cash=500.00`**.
- Legacy `transfers` row count unchanged: **`1`** (valid transfer preserved; orphaned transfer excluded by V006 FK/existence filter and retained in `user_backup`).

---

## 5. Deployed Version Comparison

| Component | Observed Commit / Version |
|---|---|
| **Local Git `HEAD` (`main`)** | `260a0cb3a674513fe1adc03b392e13179f916f80` |
| **GitHub `origin/main`** | `260a0cb3a674513fe1adc03b392e13179f916f80` (matches local HEAD before uncommitted stabilization changes) |
| **Render Backend** | Live at `https://expense-tracker-t2fd.onrender.com` (cold-sleeping during probe; dashboard commit SHA requires manual verification) |
| **Vercel Frontend** | Dashboard commit SHA requires manual verification |
| **Neon Production DB** | PostgreSQL `18.7`, 9 public tables (`transfers` and `processed_sync_operations` pending `V006`) |

---

## 6. Final Candidate APK Details

| Property | Original (`smart-wallet.apk` — Preserved) | Candidate (`smart-wallet-stabilization.apk`) |
|---|---|---|
| **Path** | `D:\study\GitHub\Smart-Wallet-App\smart-wallet.apk` | `D:\study\GitHub\Smart-Wallet-App\smart-wallet-stabilization.apk` |
| **File Size** | `16,619,720 bytes` | `16,619,720 bytes` |
| **Timestamp** | `25-11-2026 10:54:38` | `27-12-2026 14:35:30` |
| **APK SHA-256** | `53FA82BEFB981324DBC9D465BA7BEC18A889321DFF01ADADE88BA4EF58D82289` | `8DF304181D5764F8C4F38D9F160987A6A358069310F71992BFEBF94C2C895705` |
| **Embedded JS Bundle** | `index-DFFejqfE.js` (`1,671,920 bytes`) | `index-B_qtUC1S.js` (`1,676,040 bytes`, SHA-256 `4AA70B6B1460843DD0353CC039BBFF1183C74BD2D63B1A4C8EE9C3A83BD073A5` — exact match to `frontend/dist/`) |
| **Signer SHA-256** | `4e6b5a38...41bd` (Android Debug) | `4e6b5a38...41bd` (**identical — live in-place upgrade verified on Android 36.1**) |
| **Bundled API Base URL** | `https://expense-tracker-t2fd.onrender.com` | `https://expense-tracker-t2fd.onrender.com` |

---

## 7. Release Commit Hygiene & `.gitignore` Note

**Include ONLY these source files & migration in the release commit:**
- `backend/src/main/java/com/expensetracker/controller/SyncController.java`
- `backend/src/main/java/com/expensetracker/dto/BatchSyncResponse.java`
- `backend/src/main/java/com/expensetracker/service/AccountRecoveryService.java`
- `backend/src/main/resources/db/migration/V006__add_processed_sync_operations_and_transfers.sql`
- `backend/src/test/java/com/expensetracker/service/SyncStabilizationIntegrationTest.java`
- `frontend/src/components/SyncStatusIndicator.jsx`
- `frontend/src/context/AuthContext.jsx`
- `frontend/src/lib/api.js`
- `frontend/src/lib/db.js`
- `frontend/src/lib/sync.js`
- `frontend/src/lib/syncQueue.js`
- `frontend/src/pages/Login.jsx`
- `frontend/src/tests/stabilizationSuite.test.js`

**Exclude from Git (add to `.gitignore` before committing if desired):** `backend/.env`, `*.log`, `docs/ACCOUNT_RECONCILIATION_REPORT.csv`, audit exports, and `smart-wallet-stabilization.apk`.

---

## 8. Controlled Production Deployment & Non-Destructive Rollback

1. **Take a Neon branch/snapshot backup** of `neondb`.
2. **Apply `V006__add_processed_sync_operations_and_transfers.sql`** (`ON_ERROR_STOP=1`) — additive, metadata-only backfill (`13` valid transfers matched, `13` orphaned safely excluded, zero balance changes).
3. **Commit & push only the 13 release files above** to `main`.
4. **Deploy Render backend** and wait for `/api/health` → `{"database":"UP","status":"UP"}`. Confirm logs show `hasProcessedOps=true, hasTransfers=true`.
5. **Deploy Vercel frontend** and verify login, dashboard, and two consecutive syncs (`All data is already up to date.`).
6. **Install `smart-wallet-stabilization.apk`** in-place over existing Android app (no uninstall/wipe); confirm offline open, existing session, and zero duplicate accounts.
7. **Reconcile Canara / IOB** only via explicit user-approved `manualBalanceAdjustment` (never hardcode or auto-adjust).

**Non-Destructive Rollback:** Revert Render and Vercel deployments. **DO NOT `DROP TABLE transfers` or `DROP TABLE processed_sync_operations`** once any post-V006 traffic has committed.

---

## 9. Remaining Manual Gates Before Deployment

**Status:** **`NOT READY – SPECIFIC REMAINING BLOCKERS`**

1. Confirm live **Render & Vercel deployed commit SHAs** in their dashboards (Render was cold-sleeping during probe).
2. Perform a quick **interactive UI click-through** (Website browser ↔ Android device/emulator) on a synthetic test account to visually verify the rendered sync status indicator and date/PDF/theme flows before pushing to production.
3. Explicit owner approval to commit the 13 release files, apply `V006` on Neon, and deploy.
