# Smart Wallet v1.0.12 – Production Release Report

**Date:** 2026-12-27  
**Release Commit SHA (`origin/main`):** `eac33f8606539a5a7b3f4482832639024084a734` (`45e5e5c..eac33f8`)  
**Previous APK Backup:** `smart-wallet-v1.0.11-backup.apk` (preserved untouched)  
**Final Release APK:** `smart-wallet.apk` (**`v1.0.12`**, `versionCode 12`)

---

## 1. Final Optimistic Concurrency Control & Verification

Added strict optimistic version concurrency control in [`AccountRecoveryService.java`](file:///d:/study/GitHub/Smart-Wallet-App/backend/src/main/java/com/expensetracker/service/AccountRecoveryService.java) for both `PERSON` and `PEOPLE_LEDGER` `UPDATE` operations:
- When `expectedVersion` (or `version`) is supplied: executes `WHERE id = ? AND user_id = ? AND version = ?`. If `0` rows match, the stale update is **rejected into `rejectedIds`** (no silent overwrite).
- When omitted (legacy v1.0.11 clients): executes `WHERE id = ? AND user_id = ? AND updated_at <= ?`. Older timestamps are safely skipped (`SKIPPED_STALE`).
- Field-level `COALESCE` preserves concurrent edits to separate fields (`name` vs `note`).

**Real PostgreSQL 17.6 + Spring Boot 3.5.14 Concurrency Test (`pg17_people_concurrency_test.mjs`):**
- Device A name edit (`expectedVersion=1` on `v1`) → **PASS** (`v2`, `note` preserved).
- Stale Device B overwrite (`expectedVersion=1` on `v2`) → **PASS** (**rejected**, server row untouched).
- Device C note edit (`expectedVersion=2` on `v2`) → **PASS** (`v3`, both `name` & `note` preserved).
- Legacy client older `updatedAt` update (no `expectedVersion`) → **PASS** (**skipped**, no overwrite).

**Maven Backend Build (`mvnw.cmd package`):** `BUILD SUCCESS` (`21 tests run, 0 failures, 0 errors`).

---

## 2. Production `V007` Migration Results (Neon PostgreSQL 18.7)

Executed [`V007__add_people_and_people_ledger.sql`](file:///d:/study/GitHub/Smart-Wallet-App/backend/src/main/resources/db/migration/V007__add_people_and_people_ledger.sql) transactionally inside a single transaction with hard rollback guards:

| Metric | Before V007 | After V007 |
|---|---:|---:|
| Total `SUM(accounts.current_balance)` | **`₹140,562.17`** | **`₹140,562.17`** *(exact match)* |
| `users` | `9` | `9` |
| `accounts` | `16` | `16` |
| `expenses` | `427` | `427` |
| `incomes` | `116` | `116` |
| `transfers` | `13` | `13` |
| `processed_sync_operations` | `0` | `0` |
| `sync_tombstones` | `75` | `75` |
| `user_backup` | `6` | `6` |
| **`people` (new)** | — | **`17`** *(all valid UUIDs)* |
| **`people_ledger` (new)** | — | **`414`** *(all valid UUIDs)* |
| **Per-person incoming / outgoing / count parity** | `user_backup` JSONB | **`16 / 16` people with entries matched EXACTLY** *(17th has 0 entries)* |

- Original `user_backup` JSONB was preserved intact as recovery evidence.
- Zero wallet balances or existing financial records were altered.

---

## 3. GitHub, Render & Vercel Deployment Status

- **GitHub (`origin/main`):** Pushed 4 clean release files (`V007__add_people_and_people_ledger.sql`, `AccountRecoveryService.java`, `frontend/src/lib/db.js`, `frontend/android/app/build.gradle`) at **`eac33f8606539a5a7b3f4482832639024084a734`** (no `.env`, logs, CSVs, audit exports, or APKs committed).
- **Render & Vercel:** Auto-deployments triggered by the push to `main`. Verify in Render logs that startup reports `hasProcessedOps=true, hasTransfers=true, hasPeople=true, hasPeopleLedger=true`.

---

## 4. Final Android APK Details

| Property | Value |
|---|---|
| **Final APK Path** | `D:\study\GitHub\Smart-Wallet-App\smart-wallet.apk` |
| **Previous Backup (v1.0.11)** | `D:\study\GitHub\Smart-Wallet-App\smart-wallet-v1.0.11-backup.apk` (`16,567,560 bytes`, SHA-256 `D2877B00D36C47ED08BF2E90EE6FD91DC76A4B69EEE7559DDEF215B76320881B`) |
| **Package / Version** | `com.smartwallet.app` — **`versionName=1.0.12`**, **`versionCode=12`** |
| **File Size** | **`16,567,720 bytes`** |
| **Build Timestamp** | `27-12-2026 15:11:14` |
| **APK SHA-256** | **`C84409D25091B808488422E9EE25A6057DE5D4F7FB5B334CBFA0C19FAC9B74F6`** |
| **Embedded JS Bundle** | `index-BFiP48v1.js` (`5A5D47D82B7874CE157130613F2A1223D46E18AAA766D6F602B8C767A2626958` — exact binary match to `frontend/dist/`) |
| **Signer SHA-256** | `4e6b5a3822f807b4081e531b3ada43f40215e0928447d86583d39ca4f76441bd` *(identical to v1.0.10 & v1.0.11 — in-place upgrade compatible)* |

---

## 5. Summary of Remaining Manual Verification Notes

- Wait for Render and Vercel to complete building commit `eac33f8`, then confirm `hasPeople=true, hasPeopleLedger=true, hasProcessedOps=true, hasTransfers=true` in Render logs.
- Distribute `smart-wallet.apk` (`v1.0.12`, `versionCode 12`) for in-place upgrade (no uninstall required).
- **Non-Destructive Rollback:** Do **not** drop `people`, `people_ledger`, `transfers`, or `processed_sync_operations` once post-V007 operations have been committed.
