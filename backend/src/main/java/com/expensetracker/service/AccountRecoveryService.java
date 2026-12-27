package com.expensetracker.service;

import com.expensetracker.dto.AccountRecoveryRequest;
import com.expensetracker.dto.AuthResponse;
import com.expensetracker.dto.BatchSyncRequest;
import com.expensetracker.dto.BatchSyncResponse;
import com.expensetracker.entity.User;
import com.expensetracker.entity.UserBackup;
import com.expensetracker.repository.UserBackupRepository;
import com.expensetracker.repository.UserRepository;
import com.expensetracker.security.JwtTokenProvider;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.Date;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.*;

@Service
@RequiredArgsConstructor
@Slf4j
public class AccountRecoveryService {

    private final UserRepository userRepository;
    private final UserBackupRepository userBackupRepository;
    private final PasswordEncoder passwordEncoder;
    private final JwtTokenProvider tokenProvider;
    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;

    private static final ZoneId IST_ZONE = ZoneId.of("Asia/Kolkata");

    private boolean isPostgres = false;
    private boolean hasAccountsTable = false;
    private boolean hasExpensesTable = false;
    private boolean hasIncomesTable = false;
    private boolean hasRemindersTable = false;
    private boolean hasTombstonesTable = false;
    private boolean hasProcessedOpsTable = false;
    private boolean hasTransfersTable = false;
    private boolean hasPeopleTable = false;
    private boolean hasPeopleLedgerTable = false;

    @PostConstruct
    public void init() {
        try {
            if (jdbcTemplate.getDataSource() != null) {
                try (Connection conn = jdbcTemplate.getDataSource().getConnection()) {
                    DatabaseMetaData meta = conn.getMetaData();
                    String prod = meta.getDatabaseProductName();
                    isPostgres = prod != null && prod.toLowerCase().contains("postgres");
                    hasAccountsTable = checkTable(meta, "accounts");
                    hasExpensesTable = checkTable(meta, "expenses");
                    hasIncomesTable = checkTable(meta, "incomes");
                    hasRemindersTable = checkTable(meta, "upcoming_payments");
                    hasTombstonesTable = checkTable(meta, "sync_tombstones");
                    hasProcessedOpsTable = checkTable(meta, "processed_sync_operations");
                    hasTransfersTable = checkTable(meta, "transfers");
                    hasPeopleTable = checkTable(meta, "people");
                    hasPeopleLedgerTable = checkTable(meta, "people_ledger");

                    log.info("AccountRecoveryService initialized: isPostgres={}, hasAccounts={}, hasExpenses={}, hasIncomes={}, hasTombstones={}, hasProcessedOps={}, hasTransfers={}, hasPeople={}, hasPeopleLedger={}",
                            isPostgres, hasAccountsTable, hasExpensesTable, hasIncomesTable, hasTombstonesTable, hasProcessedOpsTable, hasTransfersTable, hasPeopleTable, hasPeopleLedgerTable);

                    if (isPostgres && hasAccountsTable) {
                        try {
                            jdbcTemplate.execute(
                                    "CREATE UNIQUE INDEX IF NOT EXISTS uq_user_default_cash " +
                                    "ON accounts (user_id) " +
                                    "WHERE account_type = 'SYSTEM' OR LOWER(account_name) = 'cash'"
                            );
                        } catch (Exception e) {
                            log.warn("Could not verify unique index uq_user_default_cash: {}", e.getMessage());
                        }
                    }
                }
            }
        } catch (Exception e) {
            log.warn("Could not check metadata during AccountRecoveryService init: {}", e.getMessage());
        }
    }

    private boolean checkTable(DatabaseMetaData meta, String tableName) {
        try {
            try (ResultSet rs = meta.getTables(null, null, tableName, new String[]{"TABLE"})) {
                if (rs.next()) return true;
            }
            try (ResultSet rs = meta.getTables(null, null, tableName.toUpperCase(), new String[]{"TABLE"})) {
                if (rs.next()) return true;
            }
        } catch (Exception ignored) {}
        return false;
    }

    private boolean personBelongsToUser(UUID personId, UUID userId) {
        if (!hasPeopleTable || personId == null || userId == null) return false;
        try {
            Integer count = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM people WHERE id = ? AND user_id = ? AND deleted = FALSE",
                    Integer.class, personId, userId
            );
            return count != null && count > 0;
        } catch (Exception e) {
            return false;
        }
    }

    private boolean isEntityTombstoned(String entityId, UUID userId) {
        if (!hasTombstonesTable || entityId == null || userId == null) return false;
        try {
            Integer count = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM sync_tombstones WHERE LOWER(id) = LOWER(?) AND user_id = ?",
                    Integer.class, entityId.trim(), userId
            );
            return count != null && count > 0;
        } catch (Exception e) {
            return false;
        }
    }

    private void recordTombstone(String entityId, String entityType, UUID userId) {
        if (!isPostgres || !hasTombstonesTable || entityId == null || userId == null) return;
        try {
            jdbcTemplate.update(
                    "INSERT INTO sync_tombstones (id, entity_type, user_id, deleted_at) " +
                    "VALUES (?, ?, ?, ?) " +
                    "ON CONFLICT (id, user_id) DO UPDATE SET deleted_at = EXCLUDED.deleted_at",
                    entityId.trim().toLowerCase(), entityType.toUpperCase(), userId, Timestamp.from(Instant.now())
            );
            log.info("Recorded tombstone for {} ID: {} user: {}", entityType, entityId, userId);
        } catch (Exception e) {
            log.warn("Failed to record tombstone for entity {}: {}", entityId, e.getMessage());
        }
    }

    private boolean isTombstoned(String entityId, UUID userId) {
        if (!isPostgres || !hasTombstonesTable || entityId == null || userId == null) return false;
        try {
            Integer count = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM sync_tombstones WHERE id = ? AND user_id = ?",
                    Integer.class, entityId.trim().toLowerCase(), userId
            );
            return count != null && count > 0;
        } catch (Exception e) {
            return false;
        }
    }

    private String formatIsoTimestamp(Object timestampObj) {
        if (timestampObj == null) return null;
        if (timestampObj instanceof Timestamp) {
            return ((Timestamp) timestampObj).toInstant().toString();
        }
        if (timestampObj instanceof java.util.Date) {
            return ((java.util.Date) timestampObj).toInstant().toString();
        }
        try {
            String s = String.valueOf(timestampObj).trim();
            if (s.isEmpty()) return null;
            if (s.endsWith("Z") || s.matches(".*[+-]\\d{2}:?\\d{2}$")) {
                return s;
            }
            s = s.replace(' ', 'T');
            if (!s.endsWith("Z")) {
                s += "Z";
            }
            return Instant.parse(s).toString();
        } catch (Exception e) {
            return String.valueOf(timestampObj);
        }
    }

    /**
     * Fast, Decoupled Account Recovery:
     * Authenticates existing user or safely registers local offline user in Neon.
     * Returns 30-day JWT session immediately (<250ms) without waiting for historical uploads.
     */
    public ResponseEntity<?> recoverAccountOnly(AccountRecoveryRequest request) {
        String normalizedEmail = request.getEmail() != null ? request.getEmail().trim().toLowerCase() : "";
        String rawPassword = request.getPassword() != null ? request.getPassword() : "";

        if (normalizedEmail.isEmpty() || rawPassword.isEmpty() || rawPassword.length() < 6) {
            return ResponseEntity.badRequest().body(Map.of("message", "Valid email and password (minimum 6 characters) are required"));
        }

        Optional<User> existingUserOpt = userRepository.findByEmail(normalizedEmail);
        User user;

        if (existingUserOpt.isPresent()) {
            user = existingUserOpt.get();
            if (user.getPassword() != null && !user.getPassword().isBlank()) {
                if (!passwordEncoder.matches(rawPassword, user.getPassword())) {
                    log.warn("Account recovery rejected: Password mismatch for existing cloud user {}", normalizedEmail);
                    return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                            .body(Map.of("message", "Incorrect password for existing cloud account"));
                }
                log.info("Recovery verified existing cloud password for {}", normalizedEmail);
            } else {
                user.setPassword(passwordEncoder.encode(rawPassword));
                if (request.getFullName() != null && !request.getFullName().isBlank()) {
                    user.setFullName(request.getFullName().trim());
                }
                user = userRepository.save(user);
                log.info("Initialized password for legacy cloud user {} during recovery", normalizedEmail);
            }
        } else {
            UUID userId = null;
            if (request.getLocalUserId() != null && !request.getLocalUserId().isBlank()) {
                try {
                    UUID requestedId = UUID.fromString(request.getLocalUserId().trim());
                    if (!userRepository.existsById(requestedId)) {
                        userId = requestedId;
                    }
                } catch (Exception ignored) {}
            }
            if (userId == null) {
                userId = UUID.randomUUID();
            }

            user = User.builder()
                    .id(userId)
                    .email(normalizedEmail)
                    .fullName(request.getFullName() != null && !request.getFullName().isBlank() ? request.getFullName().trim() : normalizedEmail.split("@")[0])
                    .password(passwordEncoder.encode(rawPassword))
                    .onboardingCompleted(true)
                    .build();
            user = userRepository.save(user);
            log.info("Created cloud user during fast recovery: {} with ID: {}", normalizedEmail, user.getId());
        }

        // Generate 30-day JWT session token and refresh token immediately
        String token = tokenProvider.generateToken(user.getId(), user.getEmail(), user.getFullName());
        String refreshToken = tokenProvider.generateRefreshToken(user.getId(), user.getEmail());

        return ResponseEntity.ok(AuthResponse.builder()
                .token(token)
                .refreshToken(refreshToken)
                .expiresIn(tokenProvider.getExpirationInMs())
                .refreshExpiresIn(tokenProvider.getRefreshExpirationInMs())
                .userId(user.getId())
                .email(user.getEmail())
                .fullName(user.getFullName())
                .onboardingCompleted(true)
                .message("Account successfully recovered. Ready for offline-first usage.")
                .build());
    }

    /**
     * Backward-compatible recoverAndSync endpoint that performs fast authentication
     * and persists snapshot without blocking client indefinitely.
     */
    public ResponseEntity<?> recoverAndSync(AccountRecoveryRequest request) {
        ResponseEntity<?> authRes = recoverAccountOnly(request);
        if (!authRes.getStatusCode().is2xxSuccessful()) {
            return authRes;
        }

        AuthResponse auth = (AuthResponse) authRes.getBody();
        if (auth == null || auth.getUserId() == null) {
            return authRes;
        }

        UUID userId = auth.getUserId();
        Map<String, Object> payload = request.getPayload() != null ? request.getPayload() : new HashMap<>();

        // Save JSON backup in user_backup table
        try {
            Map<String, Object> backupWrapper = new HashMap<>(payload);
            backupWrapper.put("localUserId", userId.toString());
            backupWrapper.put("userId", userId.toString());
            backupWrapper.put("email", auth.getEmail());
            backupWrapper.put("syncedAt", Instant.now().toString());

            String jsonPayload = objectMapper.writeValueAsString(backupWrapper);
            UserBackup backup = userBackupRepository.findById(userId)
                    .orElse(new UserBackup());
            backup.setUserId(userId);
            backup.setPayload(jsonPayload);
            backup.setLastSync(LocalDateTime.now());
            userBackupRepository.save(backup);
        } catch (Exception e) {
            log.warn("Failed to save background JSON snapshot: {}", e.getMessage());
        }

        // Relational synchronization (safe, limited)
        Map<String, Integer> syncCounts = new LinkedHashMap<>();
        syncCounts.put("accounts", 0);
        syncCounts.put("expenses", 0);
        syncCounts.put("incomes", 0);
        syncCounts.put("transfers", 0);
        syncCounts.put("reminders", 0);
        syncCounts.put("people", extractList(payload, "people").size());
        syncCounts.put("peopleLedger", extractList(payload, "peopleLedger").size());

        try {
            syncRelationalTables(userId, payload, syncCounts);
        } catch (Exception e) {
            log.warn("Relational sync encountered issue during recovery: {}", e.getMessage());
        }

        auth.setSyncedCounts(syncCounts);
        return ResponseEntity.ok(auth);
    }

    private enum IdempotencyStatus { NEW, ALREADY_APPLIED, CONFLICT }

    private IdempotencyStatus checkProcessedOperation(String opId, UUID userId, String entityType, String entityId, String opType) {
        if (!hasProcessedOpsTable || opId == null || opId.isBlank()) {
            return IdempotencyStatus.NEW;
        }
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT user_id, entity_type, entity_id, operation_type FROM processed_sync_operations WHERE operation_id = ?",
                opId.trim()
        );
        if (rows.isEmpty()) {
            return IdempotencyStatus.NEW;
        }
        Map<String, Object> existing = rows.get(0);
        String exUser = String.valueOf(existing.get("user_id"));
        String exType = String.valueOf(existing.get("entity_type"));
        String exEntity = String.valueOf(existing.get("entity_id"));
        String exOp = String.valueOf(existing.get("operation_type"));

        if (exUser.equalsIgnoreCase(userId.toString())
                && exType.equalsIgnoreCase(entityType)
                && exEntity.equalsIgnoreCase(entityId)
                && exOp.equalsIgnoreCase(opType)) {
            return IdempotencyStatus.ALREADY_APPLIED;
        }
        log.warn("Conflicting operation_id reuse detected: opId={} user={} entity={}/{} op={}",
                opId, userId, entityType, entityId, opType);
        return IdempotencyStatus.CONFLICT;
    }

    private void recordProcessedOperation(String opId, UUID userId, String entityType, String entityId, String opType, String resultStatus) {
        if (!hasProcessedOpsTable || opId == null || opId.isBlank()) return;
        if (isPostgres) {
            jdbcTemplate.update(
                    "INSERT INTO processed_sync_operations (operation_id, user_id, entity_type, entity_id, operation_type, result_status, created_at) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?) ON CONFLICT (operation_id) DO NOTHING",
                    opId.trim(), userId, entityType.toUpperCase(), entityId.trim().toLowerCase(), opType.toUpperCase(), resultStatus, Timestamp.from(Instant.now())
            );
        } else {
            Integer exists = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM processed_sync_operations WHERE operation_id = ?",
                    Integer.class, opId.trim()
            );
            if (exists == null || exists == 0) {
                jdbcTemplate.update(
                        "INSERT INTO processed_sync_operations (operation_id, user_id, entity_type, entity_id, operation_type, result_status, created_at) " +
                        "VALUES (?, ?, ?, ?, ?, ?, ?)",
                        opId.trim(), userId, entityType.toUpperCase(), entityId.trim().toLowerCase(), opType.toUpperCase(), resultStatus, Timestamp.from(Instant.now())
                );
            }
        }
    }

    private boolean accountBelongsToUser(UUID accountId, UUID userId) {
        if (!hasAccountsTable || accountId == null || userId == null) return false;
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM accounts WHERE id = ? AND user_id = ?",
                Integer.class, accountId, userId
        );
        return count != null && count > 0;
    }

    private BigDecimal getMoney(Object val, BigDecimal defaultValue) {
        return getBigDecimal(val, defaultValue).setScale(2, RoundingMode.HALF_UP);
    }

    /**
     * Refresh schema metadata flags (used by integration tests after migrations run).
     */
    public void refreshTableMetadata() {
        try {
            if (jdbcTemplate.getDataSource() != null) {
                try (Connection conn = jdbcTemplate.getDataSource().getConnection()) {
                    DatabaseMetaData meta = conn.getMetaData();
                    String prod = meta.getDatabaseProductName();
                    isPostgres = prod != null && prod.toLowerCase().contains("postgres");
                    hasAccountsTable = checkTable(meta, "accounts");
                    hasExpensesTable = checkTable(meta, "expenses");
                    hasIncomesTable = checkTable(meta, "incomes");
                    hasRemindersTable = checkTable(meta, "upcoming_payments");
                    hasTombstonesTable = checkTable(meta, "sync_tombstones");
                    hasProcessedOpsTable = checkTable(meta, "processed_sync_operations");
                    hasTransfersTable = checkTable(meta, "transfers");
                }
            }
        } catch (Exception e) {
            log.warn("Could not refresh table metadata: {}", e.getMessage());
        }
    }

    /**
     * Process Batch Operations from the Persistent Sync Queue.
     * Single authoritative financial write pathway with:
     * - Persistent operation_id idempotency (processed_sync_operations)
     * - Strict authenticated user ownership checks
     * - Exact BigDecimal(2) monetary math
     * - Atomic transfer persistence (transfers table)
     * - Protection against automatic snapshot ACCOUNT UPDATE overwrites
     */
    @Transactional
    public ResponseEntity<?> processBatchSync(BatchSyncRequest request) {
        if (request == null || request.getUserId() == null || request.getOperations() == null) {
            return ResponseEntity.badRequest().body(Map.of("message", "userId and operations are required"));
        }

        UUID userId = request.getUserId();
        List<String> processedIds = new ArrayList<>();
        List<String> rejectedIds = new ArrayList<>();
        UUID defaultCashId = ensureDefaultCashAccount(userId);

        for (BatchSyncRequest.SyncOperationDto op : request.getOperations()) {
            if (op == null || op.getId() == null || op.getId().isBlank() || op.getEntityType() == null) {
                continue;
            }

            String opId = op.getId().trim();
            String entityType = op.getEntityType().trim().toUpperCase();
            String opType = op.getOperationType() != null ? op.getOperationType().trim().toUpperCase() : "CREATE";
            Map<String, Object> payload = op.getPayload() != null ? op.getPayload() : Map.of();
            UUID entityId = parseUUID(op.getEntityId());
            if (entityId == null && payload.containsKey("id")) {
                entityId = parseUUID(payload.get("id"));
            }
            if (entityId == null) {
                log.warn("Rejecting sync op {} with invalid entityId: {}", opId, op.getEntityId());
                rejectedIds.add(opId);
                continue;
            }

            try {
                // Durable server-side idempotency check
                IdempotencyStatus idem = checkProcessedOperation(opId, userId, entityType, entityId.toString(), opType);
                if (idem == IdempotencyStatus.ALREADY_APPLIED) {
                    processedIds.add(opId);
                    continue;
                }
                if (idem == IdempotencyStatus.CONFLICT) {
                    rejectedIds.add(opId);
                    continue;
                }

                String resultStatus = "APPLIED";

                if ("ACCOUNT".equals(entityType)) {
                    if ("DELETE".equals(opType)) {
                        if (hasAccountsTable) {
                            jdbcTemplate.update(
                                    "DELETE FROM accounts WHERE id = ? AND user_id = ? AND account_type <> 'SYSTEM' AND LOWER(account_name) <> 'cash'",
                                    entityId, userId
                            );
                        }
                    } else if ("CREATE".equals(opType)) {
                        String accName = getString(payload.get("accountName"), "Cash");
                        String accType = getString(payload.get("accountType"), "CUSTOM");
                        BigDecimal openingBalance = getMoney(payload.get("currentBalance"), BigDecimal.ZERO);
                        Timestamp createdAt = parseTimestamp(payload.get("createdAt"));
                        boolean isCashOrSystem = "SYSTEM".equalsIgnoreCase(accType) || "cash".equalsIgnoreCase(accName);

                        if (hasAccountsTable) {
                            if (isCashOrSystem) {
                                // Idempotent: never overwrite existing canonical Cash balance on duplicate CREATE
                                ensureDefaultCashAccount(userId);
                            } else {
                                if (isPostgres) {
                                    jdbcTemplate.update(
                                            "INSERT INTO accounts (id, account_name, account_type, created_at, current_balance, user_id) " +
                                            "VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT (id) DO NOTHING",
                                            entityId, accName, accType, createdAt, openingBalance, userId
                                    );
                                } else {
                                    if (!accountBelongsToUser(entityId, userId)) {
                                        jdbcTemplate.update(
                                                "INSERT INTO accounts (id, account_name, account_type, created_at, current_balance, user_id) " +
                                                "VALUES (?, ?, ?, ?, ?, ?)",
                                                entityId, accName, accType, createdAt, openingBalance, userId
                                        );
                                    }
                                }
                            }
                        }
                    } else if ("UPDATE".equals(opType)) {
                        // Only apply balance overwrite if explicitly flagged as a manual balance adjustment!
                        boolean isManualAdjustment = Boolean.TRUE.equals(payload.get("manualBalanceAdjustment"));
                        if (hasAccountsTable && accountBelongsToUser(entityId, userId)) {
                            String accName = getString(payload.get("accountName"), null);
                            String accType = getString(payload.get("accountType"), null);
                            if (isManualAdjustment) {
                                BigDecimal newBalance = getMoney(payload.get("currentBalance"), BigDecimal.ZERO);
                                jdbcTemplate.update(
                                        "UPDATE accounts SET current_balance = ? WHERE id = ? AND user_id = ?",
                                        newBalance, entityId, userId
                                );
                            }
                            if (accName != null && !"cash".equalsIgnoreCase(accName)) {
                                jdbcTemplate.update(
                                        "UPDATE accounts SET account_name = ?, account_type = COALESCE(?, account_type) " +
                                        "WHERE id = ? AND user_id = ? AND account_type <> 'SYSTEM'",
                                        accName, accType, entityId, userId
                                );
                            }
                            if (!isManualAdjustment && accName == null) {
                                resultStatus = "SKIPPED_SNAPSHOT";
                            }
                        } else if (hasAccountsTable) {
                            log.warn("Rejected ACCOUNT UPDATE for unowned/missing account {} by user {}", entityId, userId);
                            rejectedIds.add(opId);
                            continue;
                        }
                    }
                } else if ("EXPENSE".equals(entityType)) {
                    if ("DELETE".equals(opType)) {
                        recordTombstone(entityId.toString(), "EXPENSE", userId);
                        if (hasExpensesTable) {
                            List<Map<String, Object>> existing = jdbcTemplate.queryForList(
                                    "SELECT amount, account_id FROM expenses WHERE id = ? AND user_id = ?",
                                    entityId, userId
                            );
                            if (!existing.isEmpty()) {
                                BigDecimal oldAmount = getMoney(existing.get(0).get("amount"), BigDecimal.ZERO);
                                UUID oldAccId = parseUUID(existing.get(0).get("account_id"));
                                int deleted = jdbcTemplate.update(
                                        "DELETE FROM expenses WHERE id = ? AND user_id = ?", entityId, userId
                                );
                                if (deleted == 1 && hasAccountsTable && oldAccId != null && accountBelongsToUser(oldAccId, userId)) {
                                    jdbcTemplate.update(
                                            "UPDATE accounts SET current_balance = current_balance + ? WHERE id = ? AND user_id = ?",
                                            oldAmount, oldAccId, userId
                                    );
                                }
                            } else {
                                resultStatus = "ALREADY_DELETED";
                            }
                        }
                    } else {
                        if (isTombstoned(entityId.toString(), userId)) {
                            recordProcessedOperation(opId, userId, entityType, entityId.toString(), opType, "SKIPPED_TOMBSTONED");
                            processedIds.add(opId);
                            continue;
                        }
                        BigDecimal amount = getMoney(payload.get("amount"), BigDecimal.ZERO);
                        if (amount.compareTo(BigDecimal.ZERO) < 0) {
                            rejectedIds.add(opId);
                            continue;
                        }
                        String category = getString(payload.get("category"), "Others");
                        String description = getString(payload.get("description"), "Expense");
                        Date expenseDate = parseSqlDate(payload.get("expenseDate"), payload.get("transactionDateTime"), payload.get("createdAt"));
                        String notes = getString(payload.get("notes"), null);
                        String paymentMode = getString(payload.get("paymentMode"), "CASH");
                        UUID accId = parseUUID(payload.get("accountId"));
                        if (accId == null) {
                            accId = defaultCashId;
                        } else if (hasAccountsTable && !accountBelongsToUser(accId, userId)) {
                            log.warn("Rejected EXPENSE op {} referencing unowned account {} for user {}", opId, accId, userId);
                            rejectedIds.add(opId);
                            continue;
                        }

                        Timestamp createdAt = parseTimestamp(payload.get("createdAt"));

                        if (hasExpensesTable) {
                            List<Map<String, Object>> existing = jdbcTemplate.queryForList(
                                    "SELECT amount, account_id FROM expenses WHERE id = ? AND user_id = ?",
                                    entityId, userId
                            );

                            if (existing.isEmpty()) {
                                jdbcTemplate.update(
                                        "INSERT INTO expenses (id, amount, category, created_at, description, expense_date, notes, payment_mode, account_id, user_id) " +
                                        "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                                        entityId, amount, category, createdAt, description, expenseDate, notes, paymentMode, accId, userId
                                );
                                if (hasAccountsTable) {
                                    jdbcTemplate.update(
                                            "UPDATE accounts SET current_balance = current_balance - ? WHERE id = ? AND user_id = ?",
                                            amount, accId, userId
                                    );
                                }
                            } else {
                                BigDecimal oldAmount = getMoney(existing.get(0).get("amount"), BigDecimal.ZERO);
                                UUID oldAccId = parseUUID(existing.get(0).get("account_id"));

                                jdbcTemplate.update(
                                        "UPDATE expenses SET amount = ?, category = ?, description = ?, expense_date = ?, notes = ?, payment_mode = ?, account_id = ? " +
                                        "WHERE id = ? AND user_id = ?",
                                        amount, category, description, expenseDate, notes, paymentMode, accId, entityId, userId
                                );

                                if (hasAccountsTable) {
                                    if (oldAccId != null && oldAccId.equals(accId)) {
                                        BigDecimal diff = amount.subtract(oldAmount);
                                        if (diff.compareTo(BigDecimal.ZERO) != 0) {
                                            jdbcTemplate.update(
                                                    "UPDATE accounts SET current_balance = current_balance - ? WHERE id = ? AND user_id = ?",
                                                    diff, accId, userId
                                            );
                                        }
                                    } else {
                                        if (oldAccId != null && accountBelongsToUser(oldAccId, userId)) {
                                            jdbcTemplate.update(
                                                    "UPDATE accounts SET current_balance = current_balance + ? WHERE id = ? AND user_id = ?",
                                                    oldAmount, oldAccId, userId
                                            );
                                        }
                                        jdbcTemplate.update(
                                                "UPDATE accounts SET current_balance = current_balance - ? WHERE id = ? AND user_id = ?",
                                                amount, accId, userId
                                        );
                                    }
                                }
                            }
                        }
                    }
                } else if ("INCOME".equals(entityType)) {
                    if ("DELETE".equals(opType)) {
                        recordTombstone(entityId.toString(), "INCOME", userId);
                        if (hasIncomesTable) {
                            List<Map<String, Object>> existing = jdbcTemplate.queryForList(
                                    "SELECT amount, account_id FROM incomes WHERE id = ? AND user_id = ?",
                                    entityId, userId
                            );
                            if (!existing.isEmpty()) {
                                BigDecimal oldAmount = getMoney(existing.get(0).get("amount"), BigDecimal.ZERO);
                                UUID oldAccId = parseUUID(existing.get(0).get("account_id"));
                                int deleted = jdbcTemplate.update(
                                        "DELETE FROM incomes WHERE id = ? AND user_id = ?", entityId, userId
                                );
                                if (deleted == 1 && hasAccountsTable && oldAccId != null && accountBelongsToUser(oldAccId, userId)) {
                                    jdbcTemplate.update(
                                            "UPDATE accounts SET current_balance = current_balance - ? WHERE id = ? AND user_id = ?",
                                            oldAmount, oldAccId, userId
                                    );
                                }
                            } else {
                                resultStatus = "ALREADY_DELETED";
                            }
                        }
                    } else {
                        if (isTombstoned(entityId.toString(), userId)) {
                            recordProcessedOperation(opId, userId, entityType, entityId.toString(), opType, "SKIPPED_TOMBSTONED");
                            processedIds.add(opId);
                            continue;
                        }
                        BigDecimal amount = getMoney(payload.get("amount"), BigDecimal.ZERO);
                        if (amount.compareTo(BigDecimal.ZERO) < 0) {
                            rejectedIds.add(opId);
                            continue;
                        }
                        String description = getString(payload.get("description"), "Income");
                        Date incomeDate = parseSqlDate(payload.get("incomeDate"), payload.get("transactionDateTime"), payload.get("createdAt"));
                        String notes = getString(payload.get("notes"), null);
                        UUID accId = parseUUID(payload.get("accountId"));
                        if (accId == null) {
                            accId = defaultCashId;
                        } else if (hasAccountsTable && !accountBelongsToUser(accId, userId)) {
                            log.warn("Rejected INCOME op {} referencing unowned account {} for user {}", opId, accId, userId);
                            rejectedIds.add(opId);
                            continue;
                        }

                        Timestamp createdAt = parseTimestamp(payload.get("createdAt"));

                        if (hasIncomesTable) {
                            List<Map<String, Object>> existing = jdbcTemplate.queryForList(
                                    "SELECT amount, account_id FROM incomes WHERE id = ? AND user_id = ?",
                                    entityId, userId
                            );

                            if (existing.isEmpty()) {
                                jdbcTemplate.update(
                                        "INSERT INTO incomes (id, amount, created_at, description, income_date, notes, account_id, user_id) " +
                                        "VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                                        entityId, amount, createdAt, description, incomeDate, notes, accId, userId
                                );
                                if (hasAccountsTable) {
                                    jdbcTemplate.update(
                                            "UPDATE accounts SET current_balance = current_balance + ? WHERE id = ? AND user_id = ?",
                                            amount, accId, userId
                                    );
                                }
                            } else {
                                BigDecimal oldAmount = getMoney(existing.get(0).get("amount"), BigDecimal.ZERO);
                                UUID oldAccId = parseUUID(existing.get(0).get("account_id"));

                                jdbcTemplate.update(
                                        "UPDATE incomes SET amount = ?, description = ?, income_date = ?, notes = ?, account_id = ? " +
                                        "WHERE id = ? AND user_id = ?",
                                        amount, description, incomeDate, notes, accId, entityId, userId
                                );

                                if (hasAccountsTable) {
                                    if (oldAccId != null && oldAccId.equals(accId)) {
                                        BigDecimal diff = amount.subtract(oldAmount);
                                        if (diff.compareTo(BigDecimal.ZERO) != 0) {
                                            jdbcTemplate.update(
                                                    "UPDATE accounts SET current_balance = current_balance + ? WHERE id = ? AND user_id = ?",
                                                    diff, accId, userId
                                            );
                                        }
                                    } else {
                                        if (oldAccId != null && accountBelongsToUser(oldAccId, userId)) {
                                            jdbcTemplate.update(
                                                    "UPDATE accounts SET current_balance = current_balance - ? WHERE id = ? AND user_id = ?",
                                                    oldAmount, oldAccId, userId
                                            );
                                        }
                                        jdbcTemplate.update(
                                                "UPDATE accounts SET current_balance = current_balance + ? WHERE id = ? AND user_id = ?",
                                                amount, accId, userId
                                        );
                                    }
                                }
                            }
                        }
                    }
                } else if ("TRANSFER".equals(entityType)) {
                    BigDecimal amount = getMoney(payload.get("amount"), BigDecimal.ZERO);
                    UUID fromAccId = parseUUID(payload.get("fromAccountId"));
                    UUID toAccId = parseUUID(payload.get("toAccountId"));
                    Date transferDate = parseSqlDate(payload.get("date"), payload.get("transferDate"), payload.get("createdAt"));
                    String notes = getString(payload.get("notes"), "Self Transfer");
                    Timestamp createdAt = parseTimestamp(payload.get("createdAt"));

                    if (amount.compareTo(BigDecimal.ZERO) <= 0 || fromAccId == null || toAccId == null || fromAccId.equals(toAccId)) {
                        rejectedIds.add(opId);
                        continue;
                    }
                    if (hasAccountsTable && (!accountBelongsToUser(fromAccId, userId) || !accountBelongsToUser(toAccId, userId))) {
                        log.warn("Rejected TRANSFER op {} referencing unowned account for user {}", opId, userId);
                        rejectedIds.add(opId);
                        continue;
                    }

                    boolean shouldApplyBalance = true;
                    if (hasTransfersTable) {
                        int inserted;
                        if (isPostgres) {
                            inserted = jdbcTemplate.update(
                                    "INSERT INTO transfers (id, user_id, from_account_id, to_account_id, amount, transfer_date, notes, created_at) " +
                                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT (id) DO NOTHING",
                                    entityId, userId, fromAccId, toAccId, amount, transferDate, notes, createdAt
                            );
                        } else {
                            Integer exists = jdbcTemplate.queryForObject(
                                    "SELECT COUNT(*) FROM transfers WHERE id = ?", Integer.class, entityId
                            );
                            if (exists != null && exists > 0) {
                                inserted = 0;
                            } else {
                                inserted = jdbcTemplate.update(
                                        "INSERT INTO transfers (id, user_id, from_account_id, to_account_id, amount, transfer_date, notes, created_at) " +
                                        "VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                                        entityId, userId, fromAccId, toAccId, amount, transferDate, notes, createdAt
                                );
                            }
                        }
                        shouldApplyBalance = (inserted == 1);
                    }

                    if (shouldApplyBalance && hasAccountsTable) {
                        jdbcTemplate.update(
                                "UPDATE accounts SET current_balance = current_balance - ? WHERE id = ? AND user_id = ?",
                                amount, fromAccId, userId
                        );
                        jdbcTemplate.update(
                                "UPDATE accounts SET current_balance = current_balance + ? WHERE id = ? AND user_id = ?",
                                amount, toAccId, userId
                        );
                    } else if (!shouldApplyBalance) {
                        resultStatus = "ALREADY_APPLIED";
                    }
                } else if ("REMINDER".equals(entityType)) {
                    if ("DELETE".equals(opType)) {
                        recordTombstone(entityId.toString(), "REMINDER", userId);
                        if (hasRemindersTable && isPostgres) {
                            jdbcTemplate.update("DELETE FROM upcoming_payments WHERE id = ? AND user_id = ?", entityId, userId);
                        }
                    } else {
                        if (isTombstoned(entityId.toString(), userId)) {
                            recordProcessedOperation(opId, userId, entityType, entityId.toString(), opType, "SKIPPED_TOMBSTONED");
                            processedIds.add(opId);
                            continue;
                        }
                        String title = getString(payload.get("title"), "Reminder");
                        BigDecimal amount = getMoney(payload.get("amount"), BigDecimal.ZERO);
                        Date dueDate = parseSqlDate(payload.get("dueDate"), null, null);
                        Date reminderDate = parseSqlDate(payload.get("reminderDate"), null, null);
                        String desc = getString(payload.get("description"), "");
                        boolean completed = Boolean.TRUE.equals(payload.get("completed"));
                        boolean notified = Boolean.TRUE.equals(payload.get("reminderNotified"));
                        Timestamp createdAt = parseTimestamp(payload.get("createdAt"));

                        if (hasRemindersTable && isPostgres) {
                            jdbcTemplate.update(
                                    "INSERT INTO upcoming_payments (id, amount, completed, created_at, description, due_date, reminder_date, reminder_notified, title, user_id) " +
                                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?) " +
                                    "ON CONFLICT (id) DO UPDATE SET " +
                                    "amount = EXCLUDED.amount, " +
                                    "completed = EXCLUDED.completed, " +
                                    "description = EXCLUDED.description, " +
                                    "due_date = EXCLUDED.due_date, " +
                                    "reminder_date = EXCLUDED.reminder_date, " +
                                    "reminder_notified = EXCLUDED.reminder_notified, " +
                                    "title = EXCLUDED.title",
                                    entityId, amount, completed, createdAt, desc, dueDate, reminderDate, notified, title, userId
                            );
                        }
                    }
                } else if ("PERSON".equals(entityType) || "PEOPLE".equals(entityType)) {
                    if ("DELETE".equals(opType)) {
                        recordTombstone(entityId.toString(), "PERSON", userId);
                        if (hasPeopleTable) {
                            if (hasPeopleLedgerTable) {
                                List<String> childIds = jdbcTemplate.queryForList(
                                        "SELECT id::text FROM people_ledger WHERE person_id = ? AND user_id = ?",
                                        String.class, entityId, userId
                                );
                                for (String cid : childIds) {
                                    recordTombstone(cid, "PEOPLE_LEDGER", userId);
                                }
                                jdbcTemplate.update("DELETE FROM people_ledger WHERE person_id = ? AND user_id = ?", entityId, userId);
                            }
                            jdbcTemplate.update("DELETE FROM people WHERE id = ? AND user_id = ?", entityId, userId);
                        }
                    } else if ("CREATE".equals(opType) || "UPDATE".equals(opType)) {
                        if (isEntityTombstoned(entityId.toString(), userId)) {
                            log.info("Skipping {} {} for tombstoned person {} user {}", entityType, opType, entityId, userId);
                            resultStatus = "SKIPPED_TOMBSTONED";
                        } else if (hasPeopleTable) {
                            String name = getString(payload.get("name"), null);
                            String note = payload.containsKey("note") ? String.valueOf(payload.get("note") == null ? "" : payload.get("note")) : null;
                            Timestamp createdAt = parseTimestamp(payload.get("createdAt"));
                            Timestamp updatedAt = parseTimestamp(payload.get("updatedAt"));
                            Integer existsAny = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM people WHERE id = ?", Integer.class, entityId);
                            if (existsAny != null && existsAny > 0) {
                                if (!personBelongsToUser(entityId, userId)) {
                                    log.warn("Rejected cross-user PERSON {} for {} by user {}", opType, entityId, userId);
                                    rejectedIds.add(opId);
                                    continue;
                                }
                                Long expectedVer = parseLongOrNull(payload.containsKey("expectedVersion") ? payload.get("expectedVersion") : payload.get("version"));
                                int rowsUpdated;
                                if (expectedVer != null && expectedVer > 0) {
                                    rowsUpdated = jdbcTemplate.update(
                                            "UPDATE people SET name = COALESCE(?, name), note = COALESCE(?, note), version = version + 1, deleted = FALSE, updated_at = ? " +
                                            "WHERE id = ? AND user_id = ? AND version = ?",
                                            name, note, updatedAt, entityId, userId, expectedVer
                                    );
                                    if (rowsUpdated == 0) {
                                        log.warn("Version conflict on PERSON {} for {} (expectedVersion={})", opType, entityId, expectedVer);
                                        rejectedIds.add(opId);
                                        continue;
                                    }
                                } else {
                                    rowsUpdated = jdbcTemplate.update(
                                            "UPDATE people SET name = COALESCE(?, name), note = COALESCE(?, note), version = version + 1, deleted = FALSE, updated_at = ? " +
                                            "WHERE id = ? AND user_id = ? AND updated_at <= ?",
                                            name, note, updatedAt, entityId, userId, updatedAt
                                    );
                                    if (rowsUpdated == 0) {
                                        log.info("Skipped stale PERSON {} for {} (older updatedAt={})", opType, entityId, updatedAt);
                                        resultStatus = "SKIPPED_STALE";
                                    }
                                }
                            } else {
                                jdbcTemplate.update(
                                        "INSERT INTO people (id, user_id, name, note, version, deleted, created_at, updated_at) " +
                                        "VALUES (?, ?, ?, ?, 1, FALSE, ?, ?)",
                                        entityId, userId, name != null ? name : "Unnamed", note != null ? note : "", createdAt, updatedAt
                                );
                            }
                        }
                    }
                } else if ("PEOPLE_LEDGER".equals(entityType) || "PERSON_LEDGER".equals(entityType)) {
                    if ("DELETE".equals(opType)) {
                        recordTombstone(entityId.toString(), "PEOPLE_LEDGER", userId);
                        if (hasPeopleLedgerTable) {
                            jdbcTemplate.update("DELETE FROM people_ledger WHERE id = ? AND user_id = ?", entityId, userId);
                        }
                    } else if ("CREATE".equals(opType) || "UPDATE".equals(opType)) {
                        if (isEntityTombstoned(entityId.toString(), userId)) {
                            log.info("Skipping {} {} for tombstoned ledger entry {} user {}", entityType, opType, entityId, userId);
                            resultStatus = "SKIPPED_TOMBSTONED";
                        } else if (hasPeopleLedgerTable) {
                            UUID personId = parseUUID(payload.get("personId"));
                            if (personId == null || isEntityTombstoned(personId.toString(), userId) || !personBelongsToUser(personId, userId)) {
                                log.warn("Rejected PEOPLE_LEDGER {} for entry {} with invalid/unowned/tombstoned person {} by user {}", opType, entityId, personId, userId);
                                rejectedIds.add(opId);
                                continue;
                            }
                            BigDecimal inc = getMoney(payload.get("incomingMoney"), BigDecimal.ZERO).max(BigDecimal.ZERO);
                            BigDecimal out = getMoney(payload.get("outgoingMoney"), BigDecimal.ZERO).max(BigDecimal.ZERO);
                            String details = payload.get("details") != null ? String.valueOf(payload.get("details")).trim() : "";
                            Timestamp entryDate = parseTimestamp(payload.get("date") != null ? payload.get("date") : payload.get("createdAt"));
                            Date selectedDate = payload.get("selectedDate") != null ? parseSqlDate(payload.get("selectedDate"), null, null) : null;
                            Timestamp createdAt = parseTimestamp(payload.get("createdAt"));
                            Timestamp updatedAt = parseTimestamp(payload.get("updatedAt"));
                            Integer existsAny = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM people_ledger WHERE id = ?", Integer.class, entityId);
                            if (existsAny != null && existsAny > 0) {
                                Integer ownedCount = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM people_ledger WHERE id = ? AND user_id = ?", Integer.class, entityId, userId);
                                if (ownedCount == null || ownedCount == 0) {
                                    log.warn("Rejected cross-user PEOPLE_LEDGER {} for {} by user {}", opType, entityId, userId);
                                    rejectedIds.add(opId);
                                    continue;
                                }
                                Long expectedVer = parseLongOrNull(payload.containsKey("expectedVersion") ? payload.get("expectedVersion") : payload.get("version"));
                                int rowsUpdated;
                                if (expectedVer != null && expectedVer > 0) {
                                    rowsUpdated = jdbcTemplate.update(
                                            "UPDATE people_ledger SET person_id = ?, entry_date = ?, selected_date = ?, details = ?, incoming_money = ?, outgoing_money = ?, version = version + 1, deleted = FALSE, updated_at = ? " +
                                            "WHERE id = ? AND user_id = ? AND version = ?",
                                            personId, entryDate, selectedDate, details, inc, out, updatedAt, entityId, userId, expectedVer
                                    );
                                    if (rowsUpdated == 0) {
                                        log.warn("Version conflict on PEOPLE_LEDGER {} for {} (expectedVersion={})", opType, entityId, expectedVer);
                                        rejectedIds.add(opId);
                                        continue;
                                    }
                                } else {
                                    rowsUpdated = jdbcTemplate.update(
                                            "UPDATE people_ledger SET person_id = ?, entry_date = ?, selected_date = ?, details = ?, incoming_money = ?, outgoing_money = ?, version = version + 1, deleted = FALSE, updated_at = ? " +
                                            "WHERE id = ? AND user_id = ? AND updated_at <= ?",
                                            personId, entryDate, selectedDate, details, inc, out, updatedAt, entityId, userId, updatedAt
                                    );
                                    if (rowsUpdated == 0) {
                                        log.info("Skipped stale PEOPLE_LEDGER {} for {} (older updatedAt={})", opType, entityId, updatedAt);
                                        resultStatus = "SKIPPED_STALE";
                                    }
                                }
                            } else {
                                jdbcTemplate.update(
                                        "INSERT INTO people_ledger (id, user_id, person_id, entry_date, selected_date, details, incoming_money, outgoing_money, version, deleted, created_at, updated_at) " +
                                        "VALUES (?, ?, ?, ?, ?, ?, ?, ?, 1, FALSE, ?, ?)",
                                        entityId, userId, personId, entryDate, selectedDate, details, inc, out, createdAt, updatedAt
                                );
                            }
                        }
                    }
                }

                // Atomically commit idempotency record in the same DB transaction
                recordProcessedOperation(opId, userId, entityType, entityId.toString(), opType, resultStatus);
                processedIds.add(opId);
            } catch (Exception e) {
                log.warn("Failed to process sync operation {}: {}", opId, e.getMessage());
                rejectedIds.add(opId);
            }
        }

        String status = rejectedIds.isEmpty() ? "SUCCESS" : (processedIds.isEmpty() ? "FAILED" : "PARTIAL");
        return ResponseEntity.ok(BatchSyncResponse.builder()
                .status(status)
                .processedIds(processedIds)
                .rejectedIds(rejectedIds)
                .processedCount(processedIds.size())
                .message("Processed " + processedIds.size() + " operation(s), rejected " + rejectedIds.size())
                .build());
    }

    public void reconcileAndConstrainAccounts() {
        if (!hasAccountsTable) return;
        try {
            log.info("Starting Cash account reconciliation and deduplication...");
            List<UUID> usersWithDupes = jdbcTemplate.query(
                    "SELECT user_id FROM accounts " +
                    "WHERE LOWER(account_name) = 'cash' OR account_type = 'SYSTEM' " +
                    "GROUP BY user_id HAVING count(*) > 1",
                    (rs, rowNum) -> UUID.fromString(rs.getString("user_id"))
            );

            log.info("Found {} user(s) with multiple Cash accounts needing reconciliation", usersWithDupes.size());

            for (UUID userId : usersWithDupes) {
                reconcileUserCashAccounts(userId);
            }

            if (isPostgres) {
                try {
                    jdbcTemplate.execute(
                            "CREATE UNIQUE INDEX IF NOT EXISTS uq_user_default_cash " +
                            "ON accounts (user_id) " +
                            "WHERE account_type = 'SYSTEM' OR LOWER(account_name) = 'cash'"
                    );
                    log.info("PostgreSQL unique index uq_user_default_cash verified.");
                } catch (Exception e) {
                    log.warn("Could not create unique index uq_user_default_cash: {}", e.getMessage());
                }
            }
        } catch (Exception e) {
            log.warn("Error during account reconciliation: {}", e.getMessage());
        }
    }

    public void reconcileUserCashAccounts(UUID userId) {
        if (!hasAccountsTable) return;
        try {
            List<Map<String, Object>> candidates = jdbcTemplate.queryForList(
                    "SELECT id, account_name, account_type, current_balance, created_at FROM accounts " +
                    "WHERE user_id = ? AND (LOWER(account_name) = 'cash' OR account_type = 'SYSTEM')",
                    userId
            );

            if (candidates.size() <= 1) return;

            UUID canonicalId = null;
            long bestScore = -1;
            Timestamp oldestCreatedAt = null;

            for (Map<String, Object> c : candidates) {
                UUID id = UUID.fromString(String.valueOf(c.get("id")));
                BigDecimal bal = getBigDecimal(c.get("current_balance"), BigDecimal.ZERO);
                Timestamp createdAt = null;
                Object rawCreated = c.get("created_at");
                if (rawCreated instanceof Timestamp) {
                    createdAt = (Timestamp) rawCreated;
                }

                int expCount = 0;
                int incCount = 0;
                if (hasExpensesTable) {
                    Integer count = jdbcTemplate.queryForObject(
                            "SELECT COUNT(*) FROM expenses WHERE account_id = ? AND user_id = ?",
                            Integer.class, id, userId);
                    if (count != null) expCount = count;
                }
                if (hasIncomesTable) {
                    Integer count = jdbcTemplate.queryForObject(
                            "SELECT COUNT(*) FROM incomes WHERE account_id = ? AND user_id = ?",
                            Integer.class, id, userId);
                    if (count != null) incCount = count;
                }

                long score = (expCount + incCount) * 1000L + (bal.compareTo(BigDecimal.ZERO) != 0 ? 100L : 0L);

                if (score > bestScore || (score == bestScore && (oldestCreatedAt == null || (createdAt != null && createdAt.before(oldestCreatedAt))))) {
                    bestScore = score;
                    canonicalId = id;
                    oldestCreatedAt = createdAt;
                }
            }

            if (canonicalId == null) return;

            log.info("Reconciling user {} Cash accounts: selected canonical ID {}", userId, canonicalId);

            for (Map<String, Object> c : candidates) {
                UUID dupId = UUID.fromString(String.valueOf(c.get("id")));
                if (dupId.equals(canonicalId)) continue;

                BigDecimal dupBal = getBigDecimal(c.get("current_balance"), BigDecimal.ZERO);
                BigDecimal dupExpenses = BigDecimal.ZERO;
                BigDecimal dupIncomes = BigDecimal.ZERO;

                if (hasExpensesTable) {
                    BigDecimal sumExp = jdbcTemplate.queryForObject(
                            "SELECT COALESCE(SUM(amount), 0) FROM expenses WHERE account_id = ? AND user_id = ?",
                            BigDecimal.class, dupId, userId);
                    if (sumExp != null) dupExpenses = sumExp;
                    jdbcTemplate.update("UPDATE expenses SET account_id = ? WHERE account_id = ? AND user_id = ?",
                            canonicalId, dupId, userId);
                }

                if (hasIncomesTable) {
                    BigDecimal sumInc = jdbcTemplate.queryForObject(
                            "SELECT COALESCE(SUM(amount), 0) FROM incomes WHERE account_id = ? AND user_id = ?",
                            BigDecimal.class, dupId, userId);
                    if (sumInc != null) dupIncomes = sumInc;
                    jdbcTemplate.update("UPDATE incomes SET account_id = ? WHERE account_id = ? AND user_id = ?",
                            canonicalId, dupId, userId);
                }

                // If duplicate had transactions, apply net delta to canonical
                if (dupExpenses.compareTo(BigDecimal.ZERO) > 0 || dupIncomes.compareTo(BigDecimal.ZERO) > 0) {
                    BigDecimal netDelta = dupIncomes.subtract(dupExpenses);
                    jdbcTemplate.update("UPDATE accounts SET current_balance = current_balance + ? WHERE id = ? AND user_id = ?",
                            netDelta, canonicalId, userId);
                } else if (dupBal.compareTo(BigDecimal.ZERO) != 0) {
                    BigDecimal canonBal = getBigDecimal(jdbcTemplate.queryForObject(
                            "SELECT current_balance FROM accounts WHERE id = ? AND user_id = ?",
                            BigDecimal.class, canonicalId, userId), BigDecimal.ZERO);
                    if (canonBal.compareTo(BigDecimal.ZERO) == 0) {
                        jdbcTemplate.update("UPDATE accounts SET current_balance = ? WHERE id = ? AND user_id = ?",
                                dupBal, canonicalId, userId);
                    }
                }

                jdbcTemplate.update("DELETE FROM accounts WHERE id = ? AND user_id = ?", dupId, userId);
                log.info("Safely deleted duplicate Cash account {} for user {}", dupId, userId);
            }

            jdbcTemplate.update("UPDATE accounts SET account_name = 'Cash', account_type = 'SYSTEM' WHERE id = ? AND user_id = ?",
                    canonicalId, userId);

        } catch (Exception e) {
            log.warn("Failed to reconcile Cash accounts for user {}: {}", userId, e.getMessage());
        }
    }

    public UUID ensureDefaultCashAccount(UUID userId) {
        if (!hasAccountsTable) return UUID.randomUUID();
        try {
            List<UUID> existing = jdbcTemplate.query(
                    "SELECT id FROM accounts WHERE user_id = ? AND (account_type = 'SYSTEM' OR LOWER(account_name) = 'cash') " +
                    "ORDER BY ABS(current_balance) DESC, created_at ASC LIMIT 1",
                    (rs, rowNum) -> UUID.fromString(rs.getString("id")),
                    userId
            );
            if (!existing.isEmpty()) {
                return existing.get(0);
            }
            UUID cashId = UUID.randomUUID();
            if (isPostgres) {
                jdbcTemplate.update(
                        "INSERT INTO accounts (id, account_name, account_type, created_at, current_balance, user_id) " +
                        "VALUES (?, 'Cash', 'SYSTEM', ?, 0, ?) ON CONFLICT DO NOTHING",
                        cashId, Timestamp.from(Instant.now()), userId
                );
            } else {
                jdbcTemplate.update(
                        "INSERT INTO accounts (id, account_name, account_type, created_at, current_balance, user_id) " +
                        "VALUES (?, 'Cash', 'SYSTEM', ?, 0, ?)",
                        cashId, Timestamp.from(Instant.now()), userId
                );
            }
            List<UUID> confirmed = jdbcTemplate.query(
                    "SELECT id FROM accounts WHERE user_id = ? AND (account_type = 'SYSTEM' OR LOWER(account_name) = 'cash') LIMIT 1",
                    (rs, rowNum) -> UUID.fromString(rs.getString("id")),
                    userId
            );
            return !confirmed.isEmpty() ? confirmed.get(0) : cashId;
        } catch (Exception e) {
            log.warn("Could not ensure default cash account for user {}", userId, e);
            return UUID.randomUUID();
        }
    }

    @SuppressWarnings("unchecked")
    @Transactional
    public void syncRelationalTables(UUID userId, Map<String, Object> payload, Map<String, Integer> syncCounts) {
        List<Map<String, Object>> accounts = extractList(payload, "accounts");
        Set<UUID> validAccountIds = new HashSet<>();
        Map<UUID, UUID> remappedAccountIds = new HashMap<>();

        UUID defaultCashAccountId = ensureDefaultCashAccount(userId);
        validAccountIds.add(defaultCashAccountId);

        for (Map<String, Object> acc : accounts) {
            try {
                UUID accId = parseUUID(acc.get("id"));
                if (accId == null) accId = UUID.randomUUID();

                String accName = getString(acc.get("accountName"), "Cash");
                String accType = getString(acc.get("accountType"), "CUSTOM");
                BigDecimal balance = getBigDecimal(acc.get("currentBalance"), BigDecimal.ZERO);
                Timestamp createdAt = parseTimestamp(acc.get("createdAt"));

                boolean isCashOrSystem = "SYSTEM".equalsIgnoreCase(accType) || "cash".equalsIgnoreCase(accName);

                if (isCashOrSystem) {
                    remappedAccountIds.put(accId, defaultCashAccountId);
                    validAccountIds.add(defaultCashAccountId);

                    if (hasAccountsTable && balance.compareTo(BigDecimal.ZERO) != 0) {
                        BigDecimal currentCanonBal = getBigDecimal(jdbcTemplate.queryForObject(
                                "SELECT current_balance FROM accounts WHERE id = ? AND user_id = ?",
                                BigDecimal.class, defaultCashAccountId, userId), BigDecimal.ZERO);
                        if (currentCanonBal.compareTo(BigDecimal.ZERO) == 0) {
                            jdbcTemplate.update(
                                    "UPDATE accounts SET current_balance = ? WHERE id = ? AND user_id = ?",
                                    balance, defaultCashAccountId, userId
                            );
                        }
                    }
                    syncCounts.put("accounts", syncCounts.get("accounts") + 1);
                    continue;
                }

                if (hasAccountsTable && isPostgres) {
                    jdbcTemplate.update(
                            "INSERT INTO accounts (id, account_name, account_type, created_at, current_balance, user_id) " +
                            "VALUES (?, ?, ?, ?, ?, ?) " +
                            "ON CONFLICT (id) DO UPDATE SET " +
                            "account_name = EXCLUDED.account_name, " +
                            "account_type = EXCLUDED.account_type, " +
                            "current_balance = EXCLUDED.current_balance",
                            accId, accName, accType, createdAt, balance, userId
                    );
                }

                validAccountIds.add(accId);
                syncCounts.put("accounts", syncCounts.get("accounts") + 1);
            } catch (Exception e) {
                log.warn("Failed to sync account: {}", acc, e);
            }
        }

        List<Map<String, Object>> expenses = extractList(payload, "expenses");
        for (Map<String, Object> exp : expenses) {
            try {
                UUID expId = parseUUID(exp.get("id"));
                if (expId == null) expId = UUID.randomUUID();

                if (isTombstoned(expId.toString(), userId)) {
                    log.info("syncRelationalTables skipping tombstoned expense ID {}", expId);
                    continue;
                }

                BigDecimal amount = getBigDecimal(exp.get("amount"), BigDecimal.ZERO);
                String category = getString(exp.get("category"), "Others");
                String description = getString(exp.get("description"), "Expense");
                Date expenseDate = parseSqlDate(exp.get("expenseDate"), exp.get("transactionDateTime"), exp.get("createdAt"));
                String notes = getString(exp.get("notes"), null);
                String paymentMode = getString(exp.get("paymentMode"), "CASH");

                UUID accId = parseUUID(exp.get("accountId"));
                if (accId != null && remappedAccountIds.containsKey(accId)) {
                    accId = remappedAccountIds.get(accId);
                }
                if (accId == null || !validAccountIds.contains(accId)) {
                    accId = defaultCashAccountId;
                }

                Timestamp createdAt = parseTimestamp(exp.get("createdAt"));

                if (hasExpensesTable && isPostgres) {
                    jdbcTemplate.update(
                            "INSERT INTO expenses (id, amount, category, created_at, description, expense_date, notes, payment_mode, account_id, user_id) " +
                            "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?) " +
                            "ON CONFLICT (id) DO UPDATE SET " +
                            "amount = EXCLUDED.amount, " +
                            "category = EXCLUDED.category, " +
                            "description = EXCLUDED.description, " +
                            "expense_date = EXCLUDED.expense_date, " +
                            "notes = EXCLUDED.notes, " +
                            "payment_mode = EXCLUDED.payment_mode, " +
                            "account_id = EXCLUDED.account_id",
                            expId, amount, category, createdAt, description, expenseDate, notes, paymentMode, accId, userId
                    );
                }

                syncCounts.put("expenses", syncCounts.get("expenses") + 1);
            } catch (Exception e) {
                log.warn("Failed to sync expense: {}", exp, e);
            }
        }

        List<Map<String, Object>> incomes = extractList(payload, "incomes");
        for (Map<String, Object> inc : incomes) {
            try {
                UUID incId = parseUUID(inc.get("id"));
                if (incId == null) incId = UUID.randomUUID();

                if (isTombstoned(incId.toString(), userId)) {
                    log.info("syncRelationalTables skipping tombstoned income ID {}", incId);
                    continue;
                }

                BigDecimal amount = getBigDecimal(inc.get("amount"), BigDecimal.ZERO);
                String description = getString(inc.get("description"), "Income");
                Date incomeDate = parseSqlDate(inc.get("incomeDate"), inc.get("transactionDateTime"), inc.get("createdAt"));
                String notes = getString(inc.get("notes"), null);

                UUID accId = parseUUID(inc.get("accountId"));
                if (accId != null && remappedAccountIds.containsKey(accId)) {
                    accId = remappedAccountIds.get(accId);
                }
                if (accId == null || !validAccountIds.contains(accId)) {
                    accId = defaultCashAccountId;
                }

                Timestamp createdAt = parseTimestamp(inc.get("createdAt"));

                if (hasIncomesTable && isPostgres) {
                    jdbcTemplate.update(
                            "INSERT INTO incomes (id, amount, created_at, description, income_date, notes, account_id, user_id) " +
                            "VALUES (?, ?, ?, ?, ?, ?, ?, ?) " +
                            "ON CONFLICT (id) DO UPDATE SET " +
                            "amount = EXCLUDED.amount, " +
                            "description = EXCLUDED.description, " +
                            "income_date = EXCLUDED.income_date, " +
                            "notes = EXCLUDED.notes, " +
                            "account_id = EXCLUDED.account_id",
                            incId, amount, createdAt, description, incomeDate, notes, accId, userId
                    );
                }

                syncCounts.put("incomes", syncCounts.get("incomes") + 1);
            } catch (Exception e) {
                log.warn("Failed to sync income: {}", inc, e);
            }
        }
    }

    @SuppressWarnings("unchecked")
    public void enrichWithRelationalData(UUID userId, Map<String, Object> payload) {
        // Strictly READ-ONLY: never call reconcileUserCashAccounts or mutate balances during pull!
        try {
            if (hasAccountsTable) {
                List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                        "SELECT id, account_name, account_type, current_balance FROM accounts WHERE user_id = ? " +
                        "ORDER BY (CASE WHEN account_type = 'SYSTEM' OR LOWER(account_name) = 'cash' THEN 0 ELSE 1 END), created_at ASC",
                        userId
                );
                List<Map<String, Object>> accList = new ArrayList<>();
                boolean cashSeen = false;
                for (Map<String, Object> row : rows) {
                    String name = (String) row.get("account_name");
                    String type = (String) row.get("account_type");
                    boolean isCash = "SYSTEM".equalsIgnoreCase(type) || "cash".equalsIgnoreCase(name);
                    if (isCash) {
                        if (cashSeen) continue;
                        cashSeen = true;
                    }
                    Map<String, Object> a = new HashMap<>();
                    a.put("id", String.valueOf(row.get("id")));
                    a.put("accountName", isCash ? "Cash" : name);
                    a.put("accountType", isCash ? "SYSTEM" : type);
                    a.put("currentBalance", row.get("current_balance"));
                    a.put("deleted", false);
                    accList.add(a);
                }
                payload.put("accounts", accList);
            }

            if (hasTombstonesTable) {
                try {
                    List<Map<String, Object>> tRows = jdbcTemplate.queryForList(
                            "SELECT id, entity_type, deleted_at FROM sync_tombstones WHERE user_id = ? ORDER BY deleted_at DESC",
                            userId
                    );
                    List<Map<String, Object>> tombList = new ArrayList<>();
                    List<String> deletedIds = new ArrayList<>();
                    for (Map<String, Object> tRow : tRows) {
                        Map<String, Object> t = new HashMap<>();
                        String tId = String.valueOf(tRow.get("id"));
                        t.put("id", tId);
                        t.put("entityType", tRow.get("entity_type"));
                        t.put("deletedAt", formatIsoTimestamp(tRow.get("deleted_at")));
                        tombList.add(t);
                        deletedIds.add(tId.toLowerCase());
                    }
                    payload.put("tombstones", tombList);
                    payload.put("deletedIds", deletedIds);
                } catch (Exception e) {
                    log.warn("Could not load tombstones for user {}: {}", userId, e.getMessage());
                }
            }

            if (hasExpensesTable) {
                List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                        "SELECT e.id, e.amount, e.category, e.description, e.expense_date, e.notes, e.payment_mode, e.account_id, e.created_at, a.account_name " +
                        "FROM expenses e LEFT JOIN accounts a ON e.account_id = a.id " +
                        "WHERE e.user_id = ? ORDER BY e.created_at DESC",
                        userId
                );
                List<Map<String, Object>> expList = new ArrayList<>();
                for (Map<String, Object> row : rows) {
                    String eId = String.valueOf(row.get("id"));
                    if (isTombstoned(eId, userId)) {
                        continue;
                    }
                    Map<String, Object> e = new HashMap<>();
                    e.put("id", eId);
                    e.put("amount", row.get("amount"));
                    e.put("category", row.get("category"));
                    e.put("description", row.get("description"));
                    e.put("expenseDate", row.get("expense_date") != null ? row.get("expense_date").toString() : null);
                    e.put("notes", row.get("notes"));
                    e.put("paymentMode", row.get("payment_mode"));
                    e.put("accountId", row.get("account_id") != null ? String.valueOf(row.get("account_id")) : null);
                    e.put("accountName", row.get("account_name") != null ? String.valueOf(row.get("account_name")) : "Cash");
                    e.put("createdAt", formatIsoTimestamp(row.get("created_at")));
                    e.put("transactionDateTime", formatIsoTimestamp(row.get("created_at")));
                    e.put("deleted", false);
                    expList.add(e);
                }
                // Always set list even when empty so stale JSON backups cannot resurrect deleted last expense
                payload.put("expenses", expList);
            }

            if (hasIncomesTable) {
                List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                        "SELECT i.id, i.amount, i.description, i.income_date, i.notes, i.account_id, i.created_at, a.account_name " +
                        "FROM incomes i LEFT JOIN accounts a ON i.account_id = a.id " +
                        "WHERE i.user_id = ? ORDER BY i.created_at DESC",
                        userId
                );
                List<Map<String, Object>> incList = new ArrayList<>();
                for (Map<String, Object> row : rows) {
                    String iId = String.valueOf(row.get("id"));
                    if (isTombstoned(iId, userId)) {
                        continue;
                    }
                    Map<String, Object> i = new HashMap<>();
                    i.put("id", iId);
                    i.put("amount", row.get("amount"));
                    i.put("description", row.get("description"));
                    i.put("incomeDate", row.get("income_date") != null ? row.get("income_date").toString() : null);
                    i.put("notes", row.get("notes"));
                    i.put("accountId", row.get("account_id") != null ? String.valueOf(row.get("account_id")) : null);
                    i.put("accountName", row.get("account_name") != null ? String.valueOf(row.get("account_name")) : "Cash");
                    i.put("createdAt", formatIsoTimestamp(row.get("created_at")));
                    i.put("transactionDateTime", formatIsoTimestamp(row.get("created_at")));
                    i.put("deleted", false);
                    incList.add(i);
                }
                // Always set list even when empty
                payload.put("incomes", incList);
            }

            if (hasTransfersTable) {
                List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                        "SELECT id, from_account_id, to_account_id, amount, transfer_date, notes, created_at " +
                        "FROM transfers WHERE user_id = ? ORDER BY created_at DESC",
                        userId
                );
                if (!rows.isEmpty()) {
                    List<Map<String, Object>> trList = new ArrayList<>();
                    for (Map<String, Object> row : rows) {
                        Map<String, Object> t = new HashMap<>();
                        t.put("id", String.valueOf(row.get("id")));
                        t.put("fromAccountId", String.valueOf(row.get("from_account_id")));
                        t.put("toAccountId", String.valueOf(row.get("to_account_id")));
                        t.put("amount", row.get("amount"));
                        t.put("date", row.get("transfer_date") != null ? row.get("transfer_date").toString() : null);
                        t.put("notes", row.get("notes"));
                        t.put("createdAt", formatIsoTimestamp(row.get("created_at")));
                        t.put("deleted", false);
                        trList.add(t);
                    }
                    payload.put("transfers", trList);
                }
            }

            if (hasPeopleTable) {
                List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                        "SELECT id, name, note, version, created_at, updated_at " +
                        "FROM people WHERE user_id = ? AND deleted = FALSE ORDER BY name ASC, id ASC",
                        userId
                );
                List<Map<String, Object>> pList = new ArrayList<>();
                for (Map<String, Object> row : rows) {
                    Map<String, Object> p = new HashMap<>();
                    p.put("id", String.valueOf(row.get("id")));
                    p.put("name", row.get("name"));
                    p.put("note", row.get("note") != null ? row.get("note") : "");
                    p.put("version", row.get("version"));
                    p.put("createdAt", formatIsoTimestamp(row.get("created_at")));
                    p.put("updatedAt", formatIsoTimestamp(row.get("updated_at")));
                    p.put("deleted", false);
                    pList.add(p);
                }
                payload.put("people", pList);
            }

            if (hasPeopleLedgerTable) {
                List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                        "SELECT id, person_id, entry_date, selected_date, details, incoming_money, outgoing_money, version, created_at, updated_at " +
                        "FROM people_ledger WHERE user_id = ? AND deleted = FALSE ORDER BY entry_date DESC, id ASC",
                        userId
                );
                List<Map<String, Object>> lList = new ArrayList<>();
                for (Map<String, Object> row : rows) {
                    Map<String, Object> l = new HashMap<>();
                    l.put("id", String.valueOf(row.get("id")));
                    l.put("personId", String.valueOf(row.get("person_id")));
                    l.put("date", formatIsoTimestamp(row.get("entry_date")));
                    l.put("selectedDate", row.get("selected_date") != null ? row.get("selected_date").toString() : null);
                    l.put("details", row.get("details") != null ? row.get("details") : "");
                    l.put("incomingMoney", row.get("incoming_money"));
                    l.put("outgoingMoney", row.get("outgoing_money"));
                    l.put("version", row.get("version"));
                    l.put("createdAt", formatIsoTimestamp(row.get("created_at")));
                    l.put("updatedAt", formatIsoTimestamp(row.get("updated_at")));
                    l.put("deleted", false);
                    lList.add(l);
                }
                payload.put("peopleLedger", lList);
            }
        } catch (Exception e) {
            log.warn("Could not enrich with relational data: {}", e.getMessage());
        }
    }

    private List<Map<String, Object>> extractList(Map<String, Object> map, String key) {
        Object val = map.get(key);
        if (val instanceof List<?>) {
            return (List<Map<String, Object>>) val;
        }
        return Collections.emptyList();
    }

    private Long parseLongOrNull(Object val) {
        if (val == null) return null;
        try {
            if (val instanceof Number) return ((Number) val).longValue();
            String s = String.valueOf(val).trim();
            if (s.isEmpty()) return null;
            return Long.parseLong(s);
        } catch (Exception e) {
            return null;
        }
    }

    private UUID parseUUID(Object val) {
        if (val == null) return null;
        if (val instanceof UUID) return (UUID) val;
        try {
            return UUID.fromString(String.valueOf(val).trim());
        } catch (Exception e) {
            return null;
        }
    }

    private String getString(Object val, String defaultValue) {
        if (val == null) return defaultValue;
        String s = String.valueOf(val).trim();
        return s.isEmpty() ? defaultValue : s;
    }

    private BigDecimal getBigDecimal(Object val, BigDecimal defaultValue) {
        if (val == null) return defaultValue;
        try {
            if (val instanceof BigDecimal) return (BigDecimal) val;
            if (val instanceof Number) return BigDecimal.valueOf(((Number) val).doubleValue());
            return new BigDecimal(String.valueOf(val).trim());
        } catch (Exception e) {
            return defaultValue;
        }
    }

    private Timestamp parseTimestamp(Object val) {
        if (val == null) return Timestamp.from(Instant.now());
        try {
            if (val instanceof Timestamp) return (Timestamp) val;
            if (val instanceof java.util.Date) return new Timestamp(((java.util.Date) val).getTime());
            String s = String.valueOf(val).trim();
            if (s.isEmpty()) return Timestamp.from(Instant.now());
            if (s.endsWith("Z") || s.matches(".*[+-]\\d{2}:?\\d{2}$")) {
                return Timestamp.from(Instant.parse(s));
            }
            s = s.replace(' ', 'T');
            if (!s.endsWith("Z") && !s.matches(".*[+-]\\d{2}:?\\d{2}$")) {
                s += "Z";
            }
            return Timestamp.from(Instant.parse(s));
        } catch (Exception e) {
            return Timestamp.from(Instant.now());
        }
    }

    private Date parseSqlDate(Object dateVal, Object fallbackDtVal, Object fallbackCreatedVal) {
        Object val = dateVal != null ? dateVal : (fallbackDtVal != null ? fallbackDtVal : fallbackCreatedVal);
        if (val == null) return Date.valueOf(LocalDate.now(IST_ZONE));
        try {
            String s = String.valueOf(val).trim();
            if (s.length() == 10 && s.charAt(4) == '-' && s.charAt(7) == '-') {
                return Date.valueOf(s);
            }
            Timestamp ts = parseTimestamp(s);
            LocalDate istDate = ts.toInstant().atZone(IST_ZONE).toLocalDate();
            return Date.valueOf(istDate);
        } catch (Exception e) {
            return Date.valueOf(LocalDate.now(IST_ZONE));
        }
    }
}
