package com.expensetracker.service;

import com.expensetracker.controller.SyncController;
import com.expensetracker.dto.BatchSyncRequest;
import com.expensetracker.dto.BatchSyncResponse;
import com.expensetracker.entity.User;
import com.expensetracker.repository.UserRepository;
import com.expensetracker.security.JwtTokenProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
@ActiveProfiles("test")
class SyncStabilizationIntegrationTest {

    @Autowired
    private AccountRecoveryService accountRecoveryService;

    @Autowired
    private SyncController syncController;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private JwtTokenProvider jwtTokenProvider;

    private UUID userA;
    private UUID userB;
    private UUID cashA;
    private UUID bankA;
    private UUID cashB;
    private String tokenA;

    @BeforeEach
    void setupSchemaAndUsers() {
        jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS accounts (" +
                "id UUID PRIMARY KEY, account_name VARCHAR(255) NOT NULL, account_type VARCHAR(50) NOT NULL, " +
                "created_at TIMESTAMP NOT NULL, current_balance NUMERIC(15,2) NOT NULL, user_id UUID NOT NULL)");
        jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS expenses (" +
                "id UUID PRIMARY KEY, amount NUMERIC(15,2) NOT NULL, category VARCHAR(100) NOT NULL, " +
                "created_at TIMESTAMP NOT NULL, description VARCHAR(255) NOT NULL, expense_date DATE NOT NULL, " +
                "notes TEXT, payment_mode VARCHAR(50) NOT NULL, account_id UUID NOT NULL, user_id UUID NOT NULL)");
        jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS incomes (" +
                "id UUID PRIMARY KEY, amount NUMERIC(15,2) NOT NULL, created_at TIMESTAMP NOT NULL, " +
                "description VARCHAR(255) NOT NULL, income_date DATE NOT NULL, notes TEXT, " +
                "account_id UUID NOT NULL, user_id UUID NOT NULL)");
        jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS sync_tombstones (" +
                "id VARCHAR(64) NOT NULL, entity_type VARCHAR(32) NOT NULL, user_id UUID NOT NULL, " +
                "deleted_at TIMESTAMP NOT NULL, PRIMARY KEY (id, user_id))");
        jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS processed_sync_operations (" +
                "operation_id VARCHAR(64) PRIMARY KEY, user_id UUID NOT NULL, entity_type VARCHAR(32) NOT NULL, " +
                "entity_id VARCHAR(64) NOT NULL, operation_type VARCHAR(16) NOT NULL, " +
                "result_status VARCHAR(24) NOT NULL, created_at TIMESTAMP NOT NULL)");
        jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS transfers (" +
                "id UUID PRIMARY KEY, user_id UUID NOT NULL, from_account_id UUID NOT NULL, to_account_id UUID NOT NULL, " +
                "amount NUMERIC(15,2) NOT NULL, transfer_date DATE NOT NULL, notes TEXT, created_at TIMESTAMP NOT NULL)");
        jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS user_backup (" +
                "user_id UUID PRIMARY KEY, last_sync TIMESTAMP, payload JSON)");

        jdbcTemplate.execute("DELETE FROM transfers");
        jdbcTemplate.execute("DELETE FROM processed_sync_operations");
        jdbcTemplate.execute("DELETE FROM sync_tombstones");
        jdbcTemplate.execute("DELETE FROM expenses");
        jdbcTemplate.execute("DELETE FROM incomes");
        jdbcTemplate.execute("DELETE FROM accounts");
        jdbcTemplate.execute("DELETE FROM user_backup");

        accountRecoveryService.refreshTableMetadata();

        userA = UUID.randomUUID();
        userB = UUID.randomUUID();
        userRepository.save(User.builder().id(userA).email("a-" + userA + "@test.com").fullName("User A").password("hash").onboardingCompleted(true).build());
        userRepository.save(User.builder().id(userB).email("b-" + userB + "@test.com").fullName("User B").password("hash").onboardingCompleted(true).build());
        tokenA = "Bearer " + jwtTokenProvider.generateToken(userA, "a-" + userA + "@test.com", "User A");

        cashA = UUID.randomUUID();
        bankA = UUID.randomUUID();
        cashB = UUID.randomUUID();
        Timestamp now = Timestamp.from(Instant.now());
        jdbcTemplate.update("INSERT INTO accounts VALUES (?, 'Cash', 'SYSTEM', ?, 10000.00, ?)", cashA, now, userA);
        jdbcTemplate.update("INSERT INTO accounts VALUES (?, 'Bank', 'BANK', ?, 5000.00, ?)", bankA, now, userA);
        jdbcTemplate.update("INSERT INTO accounts VALUES (?, 'Cash', 'SYSTEM', ?, 999.00, ?)", cashB, now, userB);
    }

    private BigDecimal balanceOf(UUID accId) {
        return jdbcTemplate.queryForObject("SELECT current_balance FROM accounts WHERE id = ?", BigDecimal.class, accId);
    }

    private BatchSyncResponse runOps(UUID userId, BatchSyncRequest.SyncOperationDto... ops) {
        BatchSyncRequest req = BatchSyncRequest.builder().userId(userId).operations(Arrays.asList(ops)).build();
        ResponseEntity<?> res = accountRecoveryService.processBatchSync(req);
        assertEquals(200, res.getStatusCode().value());
        return (BatchSyncResponse) res.getBody();
    }

    @Test
    void testExpenseCreateEditDeleteAndMoveAccounts() {
        UUID expId = UUID.randomUUID();
        // B: Create ₹500 on Cash -> ₹9,500
        var opCreate = BatchSyncRequest.SyncOperationDto.builder()
                .id(UUID.randomUUID().toString()).entityType("EXPENSE").operationType("CREATE")
                .entityId(expId.toString()).payload(Map.of("amount", 500, "accountId", cashA.toString(), "description", "Lunch", "category", "Food", "expenseDate", "2026-12-27"))
                .build();
        BatchSyncResponse r1 = runOps(userA, opCreate);
        assertEquals(1, r1.getProcessedCount());
        assertEquals(0, new BigDecimal("9500.00").compareTo(balanceOf(cashA)));

        // Replay exact same CREATE op -> balance MUST stay ₹9,500
        BatchSyncResponse r1Replay = runOps(userA, opCreate);
        assertEquals(1, r1Replay.getProcessedCount());
        assertEquals(0, new BigDecimal("9500.00").compareTo(balanceOf(cashA)));

        // C: Edit ₹500 -> ₹550 on Cash -> ₹9,450
        var opEdit = BatchSyncRequest.SyncOperationDto.builder()
                .id(UUID.randomUUID().toString()).entityType("EXPENSE").operationType("UPDATE")
                .entityId(expId.toString()).payload(Map.of("amount", 550, "accountId", cashA.toString(), "description", "Lunch+", "category", "Food", "expenseDate", "2026-12-27"))
                .build();
        runOps(userA, opEdit);
        assertEquals(0, new BigDecimal("9450.00").compareTo(balanceOf(cashA)));

        // M: Move expense from Cash -> Bank -> Cash back to ₹10,000, Bank = ₹4,450
        var opMove = BatchSyncRequest.SyncOperationDto.builder()
                .id(UUID.randomUUID().toString()).entityType("EXPENSE").operationType("UPDATE")
                .entityId(expId.toString()).payload(Map.of("amount", 550, "accountId", bankA.toString(), "description", "Lunch+", "category", "Food", "expenseDate", "2026-12-27"))
                .build();
        runOps(userA, opMove);
        assertEquals(0, new BigDecimal("10000.00").compareTo(balanceOf(cashA)));
        assertEquals(0, new BigDecimal("4450.00").compareTo(balanceOf(bankA)));

        // D: Delete expense on Bank -> Bank back to ₹5,000
        var opDel = BatchSyncRequest.SyncOperationDto.builder()
                .id(UUID.randomUUID().toString()).entityType("EXPENSE").operationType("DELETE")
                .entityId(expId.toString()).build();
        runOps(userA, opDel);
        assertEquals(0, new BigDecimal("5000.00").compareTo(balanceOf(bankA)));

        // Replay DELETE -> NO double refund!
        var opDel2 = BatchSyncRequest.SyncOperationDto.builder()
                .id(UUID.randomUUID().toString()).entityType("EXPENSE").operationType("DELETE")
                .entityId(expId.toString()).build();
        runOps(userA, opDel2);
        assertEquals(0, new BigDecimal("5000.00").compareTo(balanceOf(bankA)));
    }

    @Test
    void testBulk70IntentionalDeletionsReverseExactlyOnce() {
        List<BatchSyncRequest.SyncOperationDto> creates = new ArrayList<>();
        List<BatchSyncRequest.SyncOperationDto> deletes = new ArrayList<>();
        BigDecimal total = BigDecimal.ZERO;
        for (int i = 1; i <= 70; i++) {
            UUID eid = UUID.randomUUID();
            BigDecimal amt = new BigDecimal(i * 10);
            total = total.add(amt);
            creates.add(BatchSyncRequest.SyncOperationDto.builder()
                    .id(UUID.randomUUID().toString()).entityType("EXPENSE").operationType("CREATE")
                    .entityId(eid.toString()).payload(Map.of("amount", amt, "accountId", cashA.toString(), "description", "E" + i, "category", "Bills", "expenseDate", "2026-12-27"))
                    .build());
            deletes.add(BatchSyncRequest.SyncOperationDto.builder()
                    .id(UUID.randomUUID().toString()).entityType("EXPENSE").operationType("DELETE")
                    .entityId(eid.toString()).build());
        }
        runOps(userA, creates.toArray(new BatchSyncRequest.SyncOperationDto[0]));
        assertEquals(0, new BigDecimal("10000.00").subtract(total).compareTo(balanceOf(cashA)));

        // Delete all 70 once, then replay all 70 deletes
        runOps(userA, deletes.toArray(new BatchSyncRequest.SyncOperationDto[0]));
        assertEquals(0, new BigDecimal("10000.00").compareTo(balanceOf(cashA)));

        runOps(userA, deletes.toArray(new BatchSyncRequest.SyncOperationDto[0]));
        assertEquals(0, new BigDecimal("10000.00").compareTo(balanceOf(cashA)));
    }

    @Test
    void testTransferReplay20TimesPreservesBalances() {
        UUID txfrId = UUID.randomUUID();
        String opId = UUID.randomUUID().toString();
        var op = BatchSyncRequest.SyncOperationDto.builder()
                .id(opId).entityType("TRANSFER").operationType("CREATE")
                .entityId(txfrId.toString())
                .payload(Map.of("fromAccountId", cashA.toString(), "toAccountId", bankA.toString(), "amount", 2000, "date", "2026-12-27"))
                .build();

        // Replay same op 20 times
        for (int i = 0; i < 20; i++) {
            BatchSyncResponse res = runOps(userA, op);
            assertEquals(1, res.getProcessedCount());
        }
        // Also replay with NEW opId but SAME transfer entityId -> transfers table PK prevents double apply!
        var opNewId = BatchSyncRequest.SyncOperationDto.builder()
                .id(UUID.randomUUID().toString()).entityType("TRANSFER").operationType("CREATE")
                .entityId(txfrId.toString())
                .payload(Map.of("fromAccountId", cashA.toString(), "toAccountId", bankA.toString(), "amount", 2000, "date", "2026-12-27"))
                .build();
        runOps(userA, opNewId);

        assertEquals(0, new BigDecimal("8000.00").compareTo(balanceOf(cashA)));
        assertEquals(0, new BigDecimal("7000.00").compareTo(balanceOf(bankA)));
        assertEquals(0, new BigDecimal("15000.00").compareTo(balanceOf(cashA).add(balanceOf(bankA))));
        assertEquals(1, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM transfers WHERE user_id = ?", Integer.class, userA));
    }

    @Test
    void testConcurrentDevicesAndStaleSnapshotIgnored() {
        // G: Device A spends ₹500, Device B spends ₹300 -> ₹9,200
        runOps(userA,
                BatchSyncRequest.SyncOperationDto.builder().id(UUID.randomUUID().toString()).entityType("EXPENSE").operationType("CREATE")
                        .entityId(UUID.randomUUID().toString()).payload(Map.of("amount", 500, "accountId", cashA.toString(), "description", "A", "category", "Food", "expenseDate", "2026-12-27")).build(),
                BatchSyncRequest.SyncOperationDto.builder().id(UUID.randomUUID().toString()).entityType("EXPENSE").operationType("CREATE")
                        .entityId(UUID.randomUUID().toString()).payload(Map.of("amount", 300, "accountId", cashA.toString(), "description", "B", "category", "Food", "expenseDate", "2026-12-27")).build()
        );
        assertEquals(0, new BigDecimal("9200.00").compareTo(balanceOf(cashA)));

        // J: Stale ACCOUNT UPDATE without manualBalanceAdjustment MUST NOT overwrite ₹9,200!
        runOps(userA, BatchSyncRequest.SyncOperationDto.builder()
                .id(UUID.randomUUID().toString()).entityType("ACCOUNT").operationType("UPDATE")
                .entityId(cashA.toString()).payload(Map.of("currentBalance", 10000)).build());
        assertEquals(0, new BigDecimal("9200.00").compareTo(balanceOf(cashA)));

        // Stale /sync/update snapshot MUST NOT overwrite relational balance!
        // Note: H2 in test profile uses PostgreSQLDialect (no JSONB type), so userBackupRepository.save()
        // may return 500 in H2; either way, relational account balance MUST remain ₹9,200.
        Map<String, Object> staleSnapshot = new HashMap<>();
        staleSnapshot.put("localUserId", userA.toString());
        staleSnapshot.put("payload", Map.of("accounts", List.of(Map.of("id", cashA.toString(), "accountName", "Cash", "currentBalance", 99999))));
        syncController.update(tokenA, staleSnapshot);
        assertEquals(0, new BigDecimal("9200.00").compareTo(balanceOf(cashA)));
    }

    @Test
    void testUnauthorizedAndCrossUserOpsRejected() {
        // Unauthenticated /sync/update and /api/sync/pull -> 401
        assertEquals(401, syncController.update(null, new HashMap<>()).getStatusCode().value());
        assertEquals(401, syncController.pull(null, null, userA.toString()).getStatusCode().value());

        // Cross-user account reference in EXPENSE -> rejected!
        BatchSyncResponse res = runOps(userA, BatchSyncRequest.SyncOperationDto.builder()
                .id(UUID.randomUUID().toString()).entityType("EXPENSE").operationType("CREATE")
                .entityId(UUID.randomUUID().toString()).payload(Map.of("amount", 100, "accountId", cashB.toString(), "description", "Hack", "category", "Food", "expenseDate", "2026-12-27")).build());
        assertEquals(0, res.getProcessedCount());
        assertEquals(1, res.getRejectedIds().size());
        assertEquals(0, new BigDecimal("999.00").compareTo(balanceOf(cashB)));
    }

    @Test
    void testConflictingOperationIdReuseRejected() {
        String sharedOpId = UUID.randomUUID().toString();
        runOps(userA, BatchSyncRequest.SyncOperationDto.builder()
                .id(sharedOpId).entityType("EXPENSE").operationType("CREATE")
                .entityId(UUID.randomUUID().toString()).payload(Map.of("amount", 100, "accountId", cashA.toString(), "description", "Legit", "category", "Food", "expenseDate", "2026-12-27")).build());
        assertEquals(0, new BigDecimal("9900.00").compareTo(balanceOf(cashA)));

        // Reusing same opId for a DIFFERENT entity MUST be rejected!
        BatchSyncResponse conflictRes = runOps(userA, BatchSyncRequest.SyncOperationDto.builder()
                .id(sharedOpId).entityType("INCOME").operationType("CREATE")
                .entityId(UUID.randomUUID().toString()).payload(Map.of("amount", 50000, "accountId", cashA.toString(), "description", "Conflict", "incomeDate", "2026-12-27")).build());
        assertEquals(0, conflictRes.getProcessedCount());
        assertEquals(1, conflictRes.getRejectedIds().size());
        assertEquals(0, new BigDecimal("9900.00").compareTo(balanceOf(cashA)));
    }
}
