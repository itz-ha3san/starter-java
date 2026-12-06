package edu.softwarelab.starter.domain;

import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** Durable identity and state for one logical step in a transfer saga. */
@Repository
public class SagaStepRepository {
    private final JdbcTemplate jdbc;

    public SagaStepRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Creates a step once. Concurrent callers converge on the row protected by
     * uq_saga_steps_transfer_step and always receive its original operation_id.
     */
    @Transactional
    public SagaStep ensureStep(UUID transferId, String step) {
        UUID operationId = UUID.nameUUIDFromBytes(
                ("labbank-saga-operation:" + step + ":" + transferId)
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        UUID id = UUID.nameUUIDFromBytes(
                ("labbank-saga-step:" + step + ":" + transferId)
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        jdbc.update("""
                INSERT INTO saga_steps (id, transfer_id, step, operation_id, status)
                VALUES (?, ?, ?, ?, 'PENDING')
                ON CONFLICT (transfer_id, step) DO NOTHING
                """, id, transferId, step, operationId);
        return find(transferId, step).orElseThrow(
                () -> new IllegalStateException("Saga step insert completed but row was not found"));
    }

    /** Stores the first canonical command body; retries cannot mutate its inputs. */
    @Transactional
    public String persistCommandPayload(UUID transferId, String step, String payloadJson) {
        jdbc.update("""
                UPDATE saga_steps
                   SET command_payload = COALESCE(command_payload, ?::jsonb)
                 WHERE transfer_id = ? AND step = ?
                   AND (command_payload IS NULL OR command_payload = ?::jsonb)
                """, payloadJson, transferId, step, payloadJson);
        String canonical = jdbc.query("""
                SELECT command_payload::text
                  FROM saga_steps
                 WHERE transfer_id = ? AND step = ?
                """, (rs, rowNum) -> rs.getString(1), transferId, step).stream()
                .findFirst().orElseThrow(() ->
                        new IllegalStateException("Saga command payload is missing for step " + step));
        Boolean sameIntent = jdbc.queryForObject("""
                SELECT command_payload->'data' = ?::jsonb->'data'
                   AND command_payload->>'message_type' = ?::jsonb->>'message_type'
                   AND command_payload->>'operation_id' = ?::jsonb->>'operation_id'
                   AND command_payload->>'transaction_id' = ?::jsonb->>'transaction_id'
                   AND command_payload->>'correlation_id' = ?::jsonb->>'correlation_id'
                  FROM saga_steps
                 WHERE transfer_id = ? AND step = ?
                """, Boolean.class, payloadJson, payloadJson, payloadJson, payloadJson, payloadJson,
                transferId, step);
        if (!Boolean.TRUE.equals(sameIntent)) {
            throw new IllegalStateException("Saga step was retried with different command inputs: " + step);
        }
        return canonical;
    }

    @Transactional
    public void recordResult(UUID transferId, String step, String status, String resultJson) {
        if (!java.util.Set.of("PENDING", "APPLIED", "REJECTED", "UNKNOWN", "COMPENSATING", "FAILED")
                .contains(status)) {
            throw new IllegalArgumentException("Unsupported saga step result status: " + status);
        }
        int changed = jdbc.update("""
                UPDATE saga_steps
                   SET status = ?, result_payload = ?::jsonb, last_error = NULL
                 WHERE transfer_id = ? AND step = ?
                """, status, resultJson, transferId, step);
        if (changed != 1) throw new IllegalStateException("Saga step not found: " + step);
    }

    @Transactional
    public void recordFailure(UUID transferId, String step, String error) {
        int changed = jdbc.update("""
                UPDATE saga_steps
                   SET attempts = attempts + 1, last_error = left(?, 2000)
                 WHERE transfer_id = ? AND step = ?
                """, error == null ? "Unknown saga step failure" : error, transferId, step);
        if (changed != 1) throw new IllegalStateException("Saga step not found: " + step);
    }

    public Optional<SagaStep> find(UUID transferId, String step) {
        return jdbc.query("""
                SELECT id, transfer_id, step, operation_id, status, attempts,
                       command_payload::text, result_payload::text, last_error
                  FROM saga_steps
                 WHERE transfer_id = ? AND step = ?
                """, SagaStepRepository::mapRow, transferId, step).stream().findFirst();
    }

    /** Resolves a reply using the persisted logical operation identity. */
    public Optional<SagaStep> findByOperationId(UUID operationId) {
        return jdbc.query("""
                SELECT id, transfer_id, step, operation_id, status, attempts,
                       command_payload::text, result_payload::text, last_error
                  FROM saga_steps
                 WHERE operation_id = ?
                """, SagaStepRepository::mapRow, operationId).stream().findFirst();
    }

    /**
     * Records a result once. UNKNOWN/PENDING may be superseded by a definitive
     * result, but APPLIED/REJECTED/FAILED are terminal and cannot be overwritten.
     */
    @Transactional
    public boolean recordResult(UUID transferId, String step, String status, String resultJson) {
        if (!java.util.Set.of("PENDING", "APPLIED", "REJECTED", "UNKNOWN", "COMPENSATING", "FAILED")
                .contains(status)) {
            throw new IllegalArgumentException("Unsupported saga step result status: " + status);
        }
        int changed = jdbc.update("""
                UPDATE saga_steps
                   SET status = ?, result_payload = ?::jsonb, last_error = NULL
                 WHERE transfer_id = ? AND step = ?
                   AND status NOT IN ('APPLIED', 'REJECTED', 'FAILED')
                """, status, resultJson, transferId, step);
        if (changed == 0) {
            boolean exists = find(transferId, step).isPresent();
            if (!exists) throw new IllegalStateException("Saga step not found: " + step);
        }
        return changed == 1;
    }

    private static SagaStep mapRow(java.sql.ResultSet rs, int rowNum)
            throws java.sql.SQLException {
        return new SagaStep(
                rs.getObject("id", UUID.class),
                rs.getObject("transfer_id", UUID.class),
                rs.getString("step"),
                rs.getObject("operation_id", UUID.class),
                rs.getString("status"),
                rs.getInt("attempts"),
                rs.getString("command_payload"),
                rs.getString("result_payload"),
                rs.getString("last_error"));
    }

    public record SagaStep(UUID id, UUID transferId, String step, UUID operationId,
                           String status, int attempts, String commandPayload,
                           String resultPayload, String lastError) { }
}
