# Smart Wallet – Final Verification Report

**Date:** 2026-12-27  
**Git HEAD:** `260a0cb3a674513fe1adc03b392e13179f916f80` (`main`, uncommitted stabilization changes; **no commit, push, deploy, or production writes performed**)  
**Final Verdict:** **NOT READY – SPECIFIC REMAINING BLOCKERS** (all database/backend/HTTP/APK verification blockers are now **resolved**; only interactive Android emulator/device in-place upgrade smoke testing and Render/Vercel dashboard commit parity verification remain prior to controlled rollout).

---

## 1. Isolated Real PostgreSQL Test Environment

- **Approach Used:** **Option A – Independent temporary PostgreSQL 17.6 cluster** initialized with installed binaries at `C:\Program Files\PostgreSQL\17\bin\` (`initdb.exe`, `postgres.exe`, `psql.exe`).
- **Isolation:**
  - Data directory: `scratch/pgtest_data` (separate from system service)
  - Endpoint: `127.0.0.1:55432` / database `smartwallet_test`
  - Existing Windows PostgreSQL service on port `5432`: **untouched**
- **Verified Product/Version:** `PostgreSQL 17.6 on x86_64-windows, compiled by msvc-19.44.35213, 64-bit`
- **Spring Boot Backend:** Actual packaged `backend/target/backend-0.0.1-SNAPSHOT.jar` (Spring Boot `3.5.14`, Java `24.0.2`) connected exclusively to `jdbc:postgresql://127.0.0.1:55432/smartwallet_test` on port `18082`.
  - Startup log verified: `AccountRecoveryService initialized: isPostgres=true, hasAccounts=true, hasExpenses=true, hasIncomes=true, hasTombstones=true, hasProcessedOps=true, hasTransfers=true`
  - Temporary daemons stopped cleanly after tests completed.

---

## 2. Complete V006 Migration Execution Results (PG17)

Executed [`V006__add_processed_sync_operations_and_transfers.sql`](file:///d:/study/GitHub/Smart-Wallet-App/backend/src/main/resources/db/migration/V006__add_processed_sync_operations_and_transfers.sql) **twice** with `ON_ERROR_STOP=1` against production-matched tables (`users`, `accounts`, `expenses`, `incomes`, `upcoming_payments`, `user_backup`, `sync_tombstones`) seeded with a synthetic legacy user (`Bank ₹1,500`, `Cash ₹500`, 1 valid JSON transfer, 1 orphaned JSON transfer):

| Check | Result |
|---|---|
| `processed_sync_operations` table + PK + index `idx_processed_sync_ops_user` | **PASS** |
| `transfers` table + PK + 3 FKs (`users`, `from_account`, `to_account`) + `CHECK (amount > 0)` + `idx_transfers_user_date` | **PASS** |
| First V006 backfill run | **`INSERT 0 1`** (valid transfer `4444...` imported; orphaned `5555...` excluded) |
| Second V006 backfill run (idempotency) | **`INSERT 0 0`** (no duplicates, no errors) |
| Legacy account balances after V006 | **`Bank = 1500.00`, `Cash = 500.00` (unchanged)** |

---

## 3. Historical Transfer Exclusion Analysis (Production Read-Only)

Read-only JDBC inspection (`InspectExcludedTransfersReadOnly.java`, rolled back) against Neon PostgreSQL 18.7:
- **Total raw JSON transfers in `user_backup`:** `26`
- **Accepted by V006 backfill:** `13`
- **Excluded by V006 backfill:** `13`
- **Invalid UUIDs / duplicate IDs / same-account / non-positive amounts:** **`0`**
- **Exact root cause of all 13 exclusions:** Every single excluded row references a historical account ID no longer present in `accounts` (`8 × FROM_ACCOUNT_MISSING`, `5 × TO_ACCOUNT_MISSING`), consistent with deleted accounts or historical Cash account consolidation.

| # | Masked Owner | Masked Transfer ID | From → To | Amount | Date | Exact Reason | Recoverable / Replay Risk | Recommended Handling |
|---:|---|---|---|---:|---|---|---|---|
| 1 | `31726a...ca6c` | `c2857b...0372` | `d2e95c...bd3b` → `60a6e7...3a04` | 500 | 2026-07-11 | `FROM_ACCOUNT_MISSING` | Not FK-safe; blocked from replay | Keep in `user_backup` only |
| 2 | `31726a...ca6c` | `cd31bb...4e6e` | `d2e95c...bd3b` → `60a6e7...3a04` | 6,500 | 2026-07-21 | `FROM_ACCOUNT_MISSING` | Not FK-safe; blocked from replay | Keep in `user_backup` only |
| 3 | `31726a...ca6c` | `2f2129...fd65` | `3d5c5c...7275` → `60a6e7...3a04` | 1,000 | 2026-11-10 | `FROM_ACCOUNT_MISSING` | Not FK-safe; blocked from replay | Keep in `user_backup` only |
| 4 | `31726a...ca6c` | `6b54b0...c598` | `60a6e7...3a04` → `3d5c5c...7275` | 1,000 | 2026-12-06 | `TO_ACCOUNT_MISSING` | Not FK-safe; blocked from replay | Keep in `user_backup` only |
| 5 | `31726a...ca6c` | `0d8176...cfc7` | `3d5c5c...7275` → `60a6e7...3a04` | 1,000 | 2026-12-16 | `FROM_ACCOUNT_MISSING` | Not FK-safe; blocked from replay | Keep in `user_backup` only |
| 6 | `8fa323...f93c` | `380073...0734` | `98d652...a86d` → `a50750...2fa8` | 2,000 | 2026-10-10 | `FROM_ACCOUNT_MISSING` | Not FK-safe; blocked from replay | Keep in `user_backup` only |
| 7 | `8fa323...f93c` | `5ea002...f13f` | `a50750...2fa8` → `98d652...a86d` | 100 | 2026-10-10 | `TO_ACCOUNT_MISSING` | Not FK-safe; blocked from replay | Keep in `user_backup` only |
| 8 | `bcf452...752b` | `6a849e...d556` | `290be7...e044` → `b9f648...2717` | 100 | 2026-07-03 | `FROM_ACCOUNT_MISSING` | Not FK-safe; blocked from replay | Keep in `user_backup` only |
| 9 | `bcf452...752b` | `e2b4d9...60fe` | `b9f648...2717` → `290be7...e044` | 100 | 2026-07-03 | `TO_ACCOUNT_MISSING` | Not FK-safe; blocked from replay | Keep in `user_backup` only |
| 10 | `bcf452...752b` | `206dc5...38f7` | `290be7...e044` → `b9f648...2717` | 157 | 2026-07-26 | `FROM_ACCOUNT_MISSING` | Not FK-safe; blocked from replay | Keep in `user_backup` only |
| 11 | `bcf452...752b` | `2dab3d...93f5` | `91cb26...8137` → `290be7...e044` | 20 | 2026-08-30 | `TO_ACCOUNT_MISSING` | Not FK-safe; blocked from replay | Keep in `user_backup` only |
| 12 | `bcf452...752b` | `254221...763f` | `91cb26...8137` → `290be7...e044` | 20 | 2026-09-02 | `TO_ACCOUNT_MISSING` | Not FK-safe; blocked from replay | Keep in `user_backup` only |
| 13 | `bcf452...752b` | `976153...43be` | `290be7...e044` → `f3e0c7...177b` | 50 | 2026-11-07 | `FROM_ACCOUNT_MISSING` | Not FK-safe; blocked from replay | Keep in `user_backup` only |

---

## 4. Real PostgreSQL 17.6 + Spring Boot HTTP Integration & Two-Client E2E Results

Test script: `scratch/pg17_e2e_test.mjs` (`processed_sync_operations = 225` persisted on PG17; **no H2 used**).

| Step / Scenario | Expected (Cash / Canara / IOB / Total) | Actual PG17 Result | Status |
|---|---|---|---|
| **INIT** | ₹465 / ₹5,000 / ₹20,000 / **₹25,465** | ₹465 / ₹5,000 / ₹20,000 / **₹25,465** | **PASS** |
| **STEP 1:** 5× unchanged pulls | **₹25,465** | **₹25,465** | **PASS** |
| **STEP 2:** Device A ₹500 expense on IOB | ₹465 / ₹5,000 / ₹19,500 / **₹24,965** | ₹465 / ₹5,000 / ₹19,500 / **₹24,965** | **PASS** |
| **STEP 3:** Device B ₹1,000 income on Canara | ₹465 / ₹6,000 / ₹19,500 / **₹25,965** | ₹465 / ₹6,000 / ₹19,500 / **₹25,965** | **PASS** |
| **STEP 4:** Transfer ₹2,000 Canara → Cash | ₹2,465 / ₹4,000 / ₹19,500 / **₹25,965** | ₹2,465 / ₹4,000 / ₹19,500 / **₹25,965** | **PASS** |
| **STEP 5:** Transfer ₹6,000 IOB → Cash | ₹8,465 / ₹4,000 / ₹13,500 / **₹25,965** | ₹8,465 / ₹4,000 / ₹13,500 / **₹25,965** | **PASS** |
| **STEP 6:** 50× repeated pulls + transfer replay | ₹8,465 / ₹4,000 / ₹13,500 / **₹25,965** (`transfers=2`) | Exact match (`transfers=2`) | **PASS** |
| **STEP 7:** Delete original ₹500 expense | ₹8,465 / ₹4,000 / ₹14,000 / **₹26,465** | ₹8,465 / ₹4,000 / ₹14,000 / **₹26,465** | **PASS** |
| **STEP 8:** Stale `/api/sync/update` & non-manual `ACCOUNT UPDATE` | Unchanged (₹8,465 / ₹4,000 / ₹14,000) | Exact match (rejected/ignored) | **PASS** |
| **Concurrent duplicate op (10× parallel)** | Debited once (IOB ₹13,900) | IOB **₹13,900** | **PASS** |
| **Reused `opId` with changed amount (₹5,000)** | Safely ignored (IOB ₹13,900) | IOB **₹13,900** | **PASS** |
| **Move expense across accounts + edit (IOB ₹100 → Canara ₹150)** | IOB ₹14,000 / Canara ₹3,850 | Exact match | **PASS** |
| **Cross-user ownership attack (User B → User A IOB)** | Rejected; IOB untouched (₹14,000) | Rejected; IOB **₹14,000** | **PASS** |
| **Bulk 70 intentional deletes + replay with NEW `opId`s** | Exact balance match | `Cash=₹8,465, Canara=₹4,000, IOB=₹14,000` (`tombstones=72`) | **PASS** |
| **Concurrent multi-device expenses (₹500 + ₹300 on IOB)** | No lost update (IOB ₹13,200) | IOB **₹13,200** | **PASS** |
| **Failed transfer rollback (missing destination)** | Rejected; Cash untouched (₹8,465) | Rejected; Cash **₹8,465** | **PASS** |

*Note:* Registration response also confirmed both `expiresIn` and `refreshExpiresIn` equal **`2592000000`** (30 days).

---

## 5. Defect Discovered & Fixed: Login Cold-Start Retry Budget

- **Defect:** `authRequestWithColdStartRetry()` in [`frontend/src/lib/api.js`](file:///d:/study/GitHub/Smart-Wallet-App/frontend/src/lib/api.js) previously used `maxAttempts = 4` with `2s + 4s + 6s = 12s` total backoff — so if Render returned **immediate** HTTP `502`/`503` responses during boot, login would fail after ~12s instead of waiting out the ~3-minute cold start.
- **Fix:** Switched to an overall deadline (`maxTotalWaitMs = 195000`, `maxAttempts = 25`, `attemptTimeoutMs = 45000`) with bounded backoff (`2s, 4s, 6s, 8s...`), request timeouts clamped to remaining deadline, and abortable backoff sleep via `AbortSignal`. Global API timeout remains **`15000 ms`**.
- **Actual Delayed-Backend HTTP Test (`scratch/cold_start_test.mjs`):**
  - Immediate `200`: succeeded on attempt 1 (`11ms`) — **PASS**
  - Invalid `401` credentials: failed immediately on attempt 1 (`0` retries) — **PASS**
  - Immediate `502` storm for 15s (exceeds old 12s budget): succeeded on attempt 5 at `20.0s` — **PASS**
  - `AbortController` cancel during hung request: aborted cleanly in `510ms` — **PASS**

---

## 6. Extracted APK Content Verification & Final Candidate Build

Rebuilt frontend (`npm run build`, `2.44s`), synced Capacitor (`0.393s`), and rebuilt [`smart-wallet-stabilization.apk`](file:///d:/study/GitHub/Smart-Wallet-App/smart-wallet-stabilization.apk) (`BUILD SUCCESSFUL in 6s`).

| Property | Original (`smart-wallet.apk` — Preserved) | Candidate (`smart-wallet-stabilization.apk`) |
|---|---|---|
| **Path** | `D:\study\GitHub\Smart-Wallet-App\smart-wallet.apk` | `D:\study\GitHub\Smart-Wallet-App\smart-wallet-stabilization.apk` |
| **File Size** | `16,619,720 bytes` | `16,619,720 bytes` |
| **Timestamp** | `25-11-2026 10:54:38` | `27-12-2026 14:35:30` |
| **APK SHA-256** | `53FA82BEFB981324DBC9D465BA7BEC18A889321DFF01ADADE88BA4EF58D82289` | `8DF304181D5764F8C4F38D9F160987A6A358069310F71992BFEBF94C2C895705` |
| **Embedded Main JS Bundle** | `index-DFFejqfE.js` (`1,671,920 bytes`) | `index-B_qtUC1S.js` (`1,676,040 bytes`) |
| **Bundle SHA-256 vs `dist/`** | Baseline | `4AA70B6B1460843DD0353CC039BBFF1183C74BD2D63B1A4C8EE9C3A83BD073A5` (**exact binary match**) |
| **Signer SHA-256** | `4e6b5a38...41bd` (Android Debug) | `4e6b5a38...41bd` (**identical — in-place upgrade compatible**) |

**Embedded Stabilization Signatures Confirmed in `smart-wallet-stabilization.apk` (`index-B_qtUC1S.js`):**
- `NEEDS_REVIEW`: **True**
- `All data is already up to date.`: **True**
- `expense-tracker-t2fd.onrender.com`: **True**
- `s elapsed). Please wait...`: **True** (deadline-based cold-start fix included)
- `195e3`: **True** (195s retry deadline)
- `previousAmount`: **True**
- `previousAccountId`: **True**
- `schemaVersion`: **True**
- `Review (`: **True**

---

## 7. Android Emulator & Deployment Compatibility Status

- **Android Environment:** SDK, `adb`, `emulator`, AVD `Medium_Phone_API_36.1`, and `WHPX(10.0.26300)` hardware acceleration are installed and available. Interactive in-place emulator/device upgrade smoke testing was **not executed** in this automated pass.
- **Git / Deployment:** Local HEAD is `260a0cb3a674513fe1adc03b392e13179f916f80` (`main`); stabilization changes remain uncommitted. Live Render/Vercel commit SHA parity must be confirmed in their respective dashboards prior to rollout.
- **Rollout Compatibility:** Legacy APKs calling `/api/sync/register` or `/api/sync/update` only update `user_backup` JSON and **cannot** overwrite relational `accounts.current_balance` once the new backend is deployed.

---

## 8. Final Conclusion & Remaining Genuine Blockers

**Status:** **`NOT READY – SPECIFIC REMAINING BLOCKERS`**

The backend, real PostgreSQL 17.6 migration & idempotency, two-client financial E2E, bulk 70-delete replay, cold-start 502-storm retry fix, and binary-verified candidate APK are **all passing**. Only two external/manual gates remain before controlled production rollout:

1. **Interactive Android emulator (`Medium_Phone_API_36.1`) or test device in-place upgrade smoke test** installing `smart-wallet-stabilization.apk` over `smart-wallet.apk` (confirming local data preservation, offline startup, and legacy queue quarantine).
2. **Render & Vercel dashboard commit SHA parity check** and **final manual approval** to commit, push, apply `V006` on Neon, and deploy.
