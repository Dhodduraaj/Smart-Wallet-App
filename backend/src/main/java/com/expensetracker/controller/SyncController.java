package com.expensetracker.controller;

import com.expensetracker.dto.BatchSyncRequest;
import com.expensetracker.entity.User;
import com.expensetracker.entity.UserBackup;
import com.expensetracker.repository.UserBackupRepository;
import com.expensetracker.repository.UserRepository;
import com.expensetracker.security.JwtTokenProvider;
import com.expensetracker.service.AccountRecoveryService;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDateTime;
import java.util.*;

@RestController
@RequestMapping({ "/api/sync", "/sync" })
@RequiredArgsConstructor
@Slf4j
public class SyncController {

    private final UserRepository userRepository;
    private final UserBackupRepository userBackupRepository;
    private final AccountRecoveryService accountRecoveryService;
    private final JwtTokenProvider tokenProvider;
    private final ObjectMapper objectMapper;

    private UUID resolveAuthenticatedUserId(String authHeader) {
        if (authHeader == null || !authHeader.startsWith("Bearer ")) {
            return null;
        }
        String token = authHeader.substring(7).trim();
        if (!tokenProvider.validateToken(token)) {
            return null;
        }
        UUID userId = tokenProvider.getUserIdFromJWT(token);
        if (userId != null) {
            return userId;
        }
        String emailFromToken = tokenProvider.getEmailFromJWT(token);
        if (emailFromToken != null && !emailFromToken.isBlank()) {
            return userRepository.findByEmail(emailFromToken.trim().toLowerCase())
                    .map(User::getId)
                    .orElse(null);
        }
        return null;
    }

    @PostMapping("/batch")
    public ResponseEntity<?> batchSync(
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestBody BatchSyncRequest request) {
        UUID authenticatedId = resolveAuthenticatedUserId(authHeader);
        if (authenticatedId == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("message", "Authentication required for batch sync"));
        }
        if (request == null || request.getOperations() == null) {
            return ResponseEntity.badRequest()
                    .body(Map.of("message", "operations payload is required"));
        }
        // Always enforce authenticated owner — never trust client-supplied userId
        request.setUserId(authenticatedId);
        log.info("Received authenticated batch sync for user: {} ({} ops)", authenticatedId, request.getOperations().size());
        return accountRecoveryService.processBatchSync(request);
    }

    @PostMapping("/register")
    public ResponseEntity<?> register(
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestBody Map<String, Object> request) {
        UUID authenticatedId = resolveAuthenticatedUserId(authHeader);
        if (authenticatedId == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("message", "Authentication required for snapshot backup"));
        }
        return saveBackupSnapshotOnly(authenticatedId, request, "User backup registered successfully");
    }

    @PostMapping("/update")
    public ResponseEntity<?> update(
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestBody Map<String, Object> request) {
        UUID authenticatedId = resolveAuthenticatedUserId(authHeader);
        if (authenticatedId == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("message", "Authentication required for snapshot backup"));
        }
        return saveBackupSnapshotOnly(authenticatedId, request, "Backup updated successfully");
    }

    /**
     * Persists the JSON backup snapshot (used by People, People Ledger, settings, profile)
     * WITHOUT overwriting relational financial tables (accounts, expenses, incomes, transfers).
     * All financial mutations MUST go through /api/sync/batch with persistent idempotency.
     */
    private ResponseEntity<?> saveBackupSnapshotOnly(UUID authenticatedId, Map<String, Object> request, String successMessage) {
        if (request == null) {
            return ResponseEntity.badRequest().body(Map.of("message", "Request body is required"));
        }

        Optional<User> existingUser = userRepository.findById(authenticatedId);
        if (existingUser.isEmpty()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of("message", "Authenticated user not found"));
        }

        // Enforce authenticated identity inside stored backup
        request.put("localUserId", authenticatedId.toString());
        request.put("userId", authenticatedId.toString());
        sanitizeRequestPayload(request);

        try {
            String payload = objectMapper.writeValueAsString(request);
            UserBackup backup = userBackupRepository.findById(authenticatedId)
                    .orElse(new UserBackup());
            backup.setUserId(authenticatedId);
            backup.setPayload(payload);
            backup.setLastSync(LocalDateTime.now());
            userBackupRepository.save(backup);
            log.info("Saved JSON backup snapshot (relational balances preserved) for user ID: {}", authenticatedId);
        } catch (Exception e) {
            log.error("Failed to serialize and save backup snapshot for user {}", authenticatedId, e);
            return ResponseEntity.internalServerError()
                    .body(Map.of("message", "Failed to store user backup"));
        }

        return ResponseEntity.ok(Map.of(
                "status", "success",
                "message", successMessage,
                "userId", authenticatedId.toString()
        ));
    }

    @GetMapping("/pull")
    public ResponseEntity<?> pull(
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestParam(required = false) String email,
            @RequestParam(required = false) String userId) {
        UUID targetUserId = resolveAuthenticatedUserId(authHeader);
        if (targetUserId == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("message", "Authentication required to pull data"));
        }

        Map<String, Object> finalPayload = new HashMap<>();

        // 1. Load non-relational data (People, People Ledger, settings, profile) from JSON backup
        Optional<UserBackup> backupOpt = userBackupRepository.findById(targetUserId);
        if (backupOpt.isPresent() && backupOpt.get().getPayload() != null) {
            try {
                @SuppressWarnings("unchecked")
                Map<String, Object> parsed = objectMapper.readValue(backupOpt.get().getPayload(), Map.class);
                if (parsed != null) {
                    Object inner = parsed.get("payload");
                    if (inner instanceof Map) {
                        @SuppressWarnings("unchecked")
                        Map<String, Object> innerMap = (Map<String, Object>) inner;
                        finalPayload.putAll(innerMap);
                    } else {
                        finalPayload.putAll(parsed);
                    }
                }
            } catch (Exception e) {
                log.warn("Failed to parse user backup JSON for user {}: {}", targetUserId, e.getMessage());
            }
        }

        // 2. Overlay authoritative relational tables (read-only: NO balance mutations, NO reconciliation)
        accountRecoveryService.enrichWithRelationalData(targetUserId, finalPayload);

        // 3. Strip any tombstoned items from finalPayload collections so stale JSON never resurrects deletions
        Object delObj = finalPayload.get("deletedIds");
        if (delObj instanceof List<?>) {
            Set<String> deletedIdSet = new HashSet<>();
            for (Object d : (List<?>) delObj) {
                if (d != null) deletedIdSet.add(d.toString().trim().toLowerCase());
            }
            if (!deletedIdSet.isEmpty()) {
                sanitizeDeletedList(finalPayload, "expenses", deletedIdSet);
                sanitizeDeletedList(finalPayload, "incomes", deletedIdSet);
                sanitizeDeletedList(finalPayload, "reminders", deletedIdSet);
                sanitizeDeletedList(finalPayload, "transfers", deletedIdSet);
                sanitizeDeletedList(finalPayload, "people", deletedIdSet);
                sanitizeDeletedList(finalPayload, "peopleLedger", deletedIdSet);
            }
        }

        Map<String, Object> response = new HashMap<>();
        response.put("userId", targetUserId.toString());
        response.put("email", email);
        response.put("payload", finalPayload);

        log.info("Assembled read-only pull payload for user ID: {}", targetUserId);
        return ResponseEntity.ok(response);
    }

    @SuppressWarnings("unchecked")
    private void sanitizeRequestPayload(Map<String, Object> request) {
        if (request == null) return;
        try {
            Object p = request.get("payload");
            if (p instanceof Map) {
                Map<String, Object> payloadMap = (Map<String, Object>) p;
                Object delObj = payloadMap.get("deletedIds");
                if (delObj instanceof List<?>) {
                    Set<String> deletedIdSet = new HashSet<>();
                    for (Object d : (List<?>) delObj) {
                        if (d != null) deletedIdSet.add(d.toString().trim().toLowerCase());
                    }
                    if (!deletedIdSet.isEmpty()) {
                        sanitizeDeletedList(payloadMap, "expenses", deletedIdSet);
                        sanitizeDeletedList(payloadMap, "incomes", deletedIdSet);
                        sanitizeDeletedList(payloadMap, "reminders", deletedIdSet);
                        sanitizeDeletedList(payloadMap, "transfers", deletedIdSet);
                        sanitizeDeletedList(payloadMap, "people", deletedIdSet);
                        sanitizeDeletedList(payloadMap, "peopleLedger", deletedIdSet);
                    }
                }
            }
        } catch (Exception ignored) {}
    }

    @SuppressWarnings("unchecked")
    private void sanitizeDeletedList(Map<String, Object> payload, String key, Set<String> deletedIds) {
        Object listObj = payload.get(key);
        if (listObj instanceof List<?>) {
            List<Map<String, Object>> list = (List<Map<String, Object>>) listObj;
            List<Map<String, Object>> filtered = new ArrayList<>();
            for (Map<String, Object> item : list) {
                if (item != null) {
                    String id = String.valueOf(item.get("id")).trim().toLowerCase();
                    if (!deletedIds.contains(id)) {
                        filtered.add(item);
                    }
                }
            }
            payload.put(key, filtered);
        }
    }
}
