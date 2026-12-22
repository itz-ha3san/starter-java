package edu.softwarelab.starter.domain;

import java.time.OffsetDateTime;
import java.util.Objects;
import java.util.Optional;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** Durable S2 REST Hold request identity and provider result. */
@Repository
public class S2HoldOperationRepository {
    private static final String SELECT_BY_TRANSFER = """
            SELECT transfer_id, idempotency_key, request_body, status, hold_id,
                   response_body, last_error, created_at, updated_at
              FROM s2_hold_operations
             WHERE transfer_id = ?
            """;

    private final JdbcTemplate jdbc;

    public S2HoldOperationRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Persists the exact request before the network call. A retry for the same
     * transfer must reuse both the original key and the original body.
     */
    @Transactional
    public HoldOperation prepare(UUID transferId, String idempotencyKey, String requestBody) {
        Objects.requireNonNull(transferId, "transferId is required");
        if (idempotencyKey == null || idempotencyKey.isBlank() || idempotencyKey.length() > 128) {
            throw new IllegalArgumentException("S2 idempotency key must contain 1 to 128 characters");
        }
        if (requestBody == null || requestBody.isBlank()) {
            throw new IllegalArgumentException("S2 Hold request body is required");
        }

        jdbc.update("""
                INSERT INTO s2_hold_operations (transfer_id, idempotency_key, request_body)
                VALUES (?, ?, ?)
                ON CONFLICT (transfer_id) DO NOTHING
                """, transferId, idempotencyKey, requestBody);

        HoldOperation existing = findByTransferId(transferId)
                .orElseThrow(() -> new IllegalStateException("S2 Hold operation was not persisted"));
        if (!idempotencyKey.equals(existing.idempotencyKey())
                || !requestBody.equals(existing.requestBody())) {
            throw new IllegalStateException(
                    "S2 Hold retry attempted to change the persisted idempotency identity or request body");
        }
        return existing;
    }

    @Transactional
    public HoldOperation markApplied(UUID transferId, UUID holdId, String responseBody) {
        Objects.requireNonNull(holdId, "holdId is required");
        if (responseBody == null || responseBody.isBlank()) {
            throw new IllegalArgumentException("S2 Hold response body is required");
        }
        jdbc.update("""
                UPDATE s2_hold_operations
                   SET status = 'APPLIED', hold_id = ?, response_body = ?,
                       last_error = NULL, updated_at = now()
                 WHERE transfer_id = ?
                   AND status IN ('PENDING','UNKNOWN')
                   AND (hold_id IS NULL OR hold_id = ?)
                """, holdId, responseBody, transferId, holdId);
        HoldOperation operation = requireOperation(transferId);
        if (!"APPLIED".equals(operation.status()) || !holdId.equals(operation.holdId())
                || !responseBody.equals(operation.responseBody())) {
            throw new IllegalStateException("Conflicting S2 Hold result for transfer " + transferId);
        }
        return operation;
    }

    @Transactional
    public HoldOperation markRejected(UUID transferId, String errorCode) {
        jdbc.update("""
                UPDATE s2_hold_operations
                   SET status = 'REJECTED', last_error = ?, updated_at = now()
                 WHERE transfer_id = ?
                   AND status IN ('PENDING','UNKNOWN')
                """, safeError(errorCode), transferId);
        HoldOperation operation = requireOperation(transferId);
        if ("APPLIED".equals(operation.status())) {
            return operation;
        }
        if (!"REJECTED".equals(operation.status()) || !safeError(errorCode).equals(operation.lastError())) {
            throw new IllegalStateException("Cannot replace a definitive S2 Hold result for transfer " + transferId);
        }
        return operation;
    }

    @Transactional
    public HoldOperation markUnknown(UUID transferId, String errorCode) {
        jdbc.update("""
                UPDATE s2_hold_operations
                   SET status = 'UNKNOWN', last_error = ?, updated_at = now()
                 WHERE transfer_id = ?
                   AND status IN ('PENDING','UNKNOWN')
                """, safeError(errorCode), transferId);
        return requireOperation(transferId);
    }

    public Optional<HoldOperation> findByTransferId(UUID transferId) {
        return jdbc.query(SELECT_BY_TRANSFER, (rs, rowNum) -> new HoldOperation(
                rs.getObject("transfer_id", UUID.class),
                rs.getString("idempotency_key"),
                rs.getString("request_body"),
                rs.getString("status"),
                rs.getObject("hold_id", UUID.class),
                rs.getString("response_body"),
                rs.getString("last_error"),
                rs.getObject("created_at", OffsetDateTime.class),
                rs.getObject("updated_at", OffsetDateTime.class)
        ), transferId).stream().findFirst();
    }

    public boolean existsByTransferId(UUID transferId) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM s2_hold_operations WHERE transfer_id = ?",
                Integer.class, transferId);
        return count != null && count > 0;
    }

    /** Oldest unresolved REST Hold operations, used for bounded crash recovery. */
    public List<UUID> findRecoverableTransferIds(OffsetDateTime updatedBefore, int limit) {
        if (updatedBefore == null || limit < 1 || limit > 100) {
            throw new IllegalArgumentException("Invalid S2 Hold recovery query bounds");
        }
        return jdbc.query("""
                SELECT transfer_id
                  FROM s2_hold_operations
                 WHERE status IN ('PENDING','UNKNOWN')
                   AND updated_at <= ?
                 ORDER BY updated_at ASC, transfer_id ASC
                 LIMIT ?
                """, (rs, rowNum) -> rs.getObject(1, UUID.class), updatedBefore, limit);
    }

    private HoldOperation requireOperation(UUID transferId) {
        return findByTransferId(transferId)
                .orElseThrow(() -> new IllegalStateException("S2 Hold operation not found: " + transferId));
    }

    private static String safeError(String value) {
        if (value == null || value.isBlank()) return "UNKNOWN";
        return value.length() <= 1000 ? value : value.substring(0, 1000);
    }

    public record HoldOperation(
            UUID transferId,
            String idempotencyKey,
            String requestBody,
            String status,
            UUID holdId,
            String responseBody,
            String lastError,
            OffsetDateTime createdAt,
            OffsetDateTime updatedAt) { }
}
