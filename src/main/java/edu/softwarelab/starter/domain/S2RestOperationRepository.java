package edu.softwarelab.starter.domain;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** Durable, immutable request identity and result for S3-owned S2 REST Capture/Release mutations. */
@Repository
public class S2RestOperationRepository {
    private static final String SELECT_BY_TRANSFER_AND_OPERATION = """
            SELECT operation_id, transfer_id, correlation_id, operation, idempotency_key, resource_id,
                   request_body, status, result_resource_id, response_body, last_error,
                   created_at, updated_at
              FROM s2_rest_operations
             WHERE transfer_id = ? AND operation = ?
            """;

    private final JdbcTemplate jdbc;

    public S2RestOperationRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Persists the exact request before dispatch and rejects any identity drift on recovery. */
    @Transactional
    public RestOperation prepare(UUID transferId, UUID correlationId, String operation, String idempotencyKey,
                                  UUID resourceId, String requestBody) {
        Objects.requireNonNull(transferId, "transferId is required");
        Objects.requireNonNull(correlationId, "correlationId is required");
        Objects.requireNonNull(resourceId, "resourceId is required");
        if (operation == null || !List.of("CAPTURE", "RELEASE").contains(operation)) {
            throw new IllegalArgumentException("Unsupported S2 REST mutation operation");
        }
        if (idempotencyKey == null || idempotencyKey.isBlank() || idempotencyKey.length() > 128) {
            throw new IllegalArgumentException("S2 idempotency key must contain 1 to 128 characters");
        }
        if (requestBody == null) {
            throw new IllegalArgumentException("S2 request body must be non-null (empty is valid for bodyless Release)");
        }

        jdbc.update("""
                INSERT INTO s2_rest_operations
                    (transfer_id, correlation_id, operation, idempotency_key, resource_id, request_body)
                VALUES (?, ?, ?, ?, ?, ?)
                ON CONFLICT (transfer_id, operation) DO NOTHING
                """, transferId, correlationId, operation, idempotencyKey, resourceId, requestBody);

        RestOperation existing = jdbc.query(SELECT_BY_TRANSFER_AND_OPERATION + " FOR UPDATE",
                (rs, rowNum) -> map(rs), transferId, operation)
                .stream().findFirst()
                .orElseThrow(() -> new IllegalStateException("S2 REST operation was not persisted"));
        if (!correlationId.equals(existing.correlationId())
                || !idempotencyKey.equals(existing.idempotencyKey())
                || !resourceId.equals(existing.resourceId())
                || !requestBody.equals(existing.requestBody())) {
            throw new IllegalStateException(
                    "S2 REST retry attempted to change the persisted correlation, key, resource or exact request body");
        }
        return existing;
    }

    @Transactional
    public RestOperation markApplied(UUID transferId, String operation,
                                     UUID resultResourceId, String responseBody) {
        Objects.requireNonNull(resultResourceId, "resultResourceId is required");
        if (responseBody == null || responseBody.isBlank()) {
            throw new IllegalArgumentException("S2 response body is required");
        }
        jdbc.update("""
                UPDATE s2_rest_operations
                   SET status = 'APPLIED', result_resource_id = ?, response_body = ?,
                       last_error = NULL, updated_at = now()
                 WHERE transfer_id = ? AND operation = ?
                   AND status IN ('PENDING', 'UNKNOWN')
                   AND (result_resource_id IS NULL OR result_resource_id = ?)
                """, resultResourceId, responseBody, transferId, operation, resultResourceId);
        RestOperation record = requireOperation(transferId, operation);
        if (!"APPLIED".equals(record.status()) || !resultResourceId.equals(record.resultResourceId())
                || !responseBody.equals(record.responseBody())) {
            throw new IllegalStateException("Conflicting S2 REST result for " + operation + " transfer " + transferId);
        }
        return record;
    }

    @Transactional
    public RestOperation markRejected(UUID transferId, String operation, String errorCode) {
        jdbc.update("""
                UPDATE s2_rest_operations
                   SET status = 'REJECTED', last_error = ?, updated_at = now()
                 WHERE transfer_id = ? AND operation = ?
                   AND status IN ('PENDING', 'UNKNOWN')
                """, safeError(errorCode), transferId, operation);
        RestOperation record = requireOperation(transferId, operation);
        if ("APPLIED".equals(record.status())) {
            return record;
        }
        if (!"REJECTED".equals(record.status()) || !safeError(errorCode).equals(record.lastError())) {
            throw new IllegalStateException("Conflicting or non-definitive S2 REST rejection for " + operation
                    + " transfer " + transferId);
        }
        return record;
    }

    @Transactional
    public RestOperation markUnknown(UUID transferId, String operation, String errorCode) {
        jdbc.update("""
                UPDATE s2_rest_operations
                   SET status = 'UNKNOWN', last_error = ?, updated_at = now()
                 WHERE transfer_id = ? AND operation = ?
                   AND status IN ('PENDING', 'UNKNOWN')
                """, safeError(errorCode), transferId, operation);
        return requireOperation(transferId, operation);
    }

    public Optional<RestOperation> find(UUID transferId, String operation) {
        return jdbc.query(SELECT_BY_TRANSFER_AND_OPERATION, (rs, rowNum) -> map(rs), transferId, operation)
                .stream().findFirst();
    }

    public List<RestOperation> findRecoverableOperations(OffsetDateTime updatedBefore, int limit) {
        if (updatedBefore == null || limit < 1 || limit > 100) {
            throw new IllegalArgumentException("Invalid S2 REST recovery query bounds");
        }
        return jdbc.query("""
                SELECT operation_id, transfer_id, correlation_id, operation, idempotency_key, resource_id,
                       request_body, status, result_resource_id, response_body, last_error,
                       created_at, updated_at
                  FROM s2_rest_operations
                 WHERE status IN ('PENDING', 'UNKNOWN') AND updated_at <= ?
                 ORDER BY updated_at ASC, transfer_id ASC, operation ASC
                 LIMIT ?
                """, (rs, rowNum) -> map(rs), updatedBefore, limit);
    }

    /** Compatibility helper for callers that only need a distinct transfer list. */
    public List<UUID> findRecoverableTransferIds(OffsetDateTime updatedBefore, int limit) {
        return findRecoverableOperations(updatedBefore, limit).stream()
                .map(RestOperation::transferId).distinct().toList();
    }

    private RestOperation requireOperation(UUID transferId, String operation) {
        return find(transferId, operation).orElseThrow(
                () -> new IllegalStateException("S2 REST operation not found: " + operation + "/" + transferId));
    }

    private static RestOperation map(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new RestOperation(
                rs.getObject("operation_id", UUID.class),
                rs.getObject("transfer_id", UUID.class),
                rs.getObject("correlation_id", UUID.class),
                rs.getString("operation"),
                rs.getString("idempotency_key"),
                rs.getObject("resource_id", UUID.class),
                rs.getString("request_body"),
                rs.getString("status"),
                rs.getObject("result_resource_id", UUID.class),
                rs.getString("response_body"),
                rs.getString("last_error"),
                rs.getObject("created_at", OffsetDateTime.class),
                rs.getObject("updated_at", OffsetDateTime.class));
    }

    private static String safeError(String value) {
        if (value == null || value.isBlank()) return "UNKNOWN";
        return value.length() <= 1000 ? value : value.substring(0, 1000);
    }

    public record RestOperation(
            UUID operationId,
            UUID transferId,
            UUID correlationId,
            String operation,
            String idempotencyKey,
            UUID resourceId,
            String requestBody,
            String status,
            UUID resultResourceId,
            String responseBody,
            String lastError,
            OffsetDateTime createdAt,
            OffsetDateTime updatedAt) { }
}
