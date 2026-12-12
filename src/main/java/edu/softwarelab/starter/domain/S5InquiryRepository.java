package edu.softwarelab.starter.domain;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class S5InquiryRepository {
    private final JdbcTemplate jdbc;
    public S5InquiryRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional
    public void startTracking(UUID transferId, OffsetDateTime now) {
        jdbc.update("""
                INSERT INTO s5_inquiry_tracking (
                    transfer_id, status, attempts, started_at,
                    deadline_at, next_attempt_at
                )
                VALUES (?, 'ACTIVE', 0, ?, ?, ?)
                ON CONFLICT (transfer_id) DO NOTHING
                """, transferId, now, now.plusHours(2), now.plusSeconds(30));
    }

    @Transactional
    public int discoverEligibleTransfers(OffsetDateTime now) {
        return jdbc.update("""
                INSERT INTO s5_inquiry_tracking (
                    transfer_id, status, attempts, started_at,
                    deadline_at, next_attempt_at
                )
                SELECT t.id, 'ACTIVE', 0, ?, ?, ?
                  FROM transfers t
                 WHERE t.is_internal = FALSE
                   AND t.status IN ('FUNDS_RESERVED', 'CLEARING', 'EXECUTING')
                   AND EXISTS (
                       SELECT 1
                         FROM outbox_messages o
                        WHERE o.aggregate_id = t.id
                          AND o.topic = 'lab.s3.s5.command.transfer.external.v3'
                   )
                   AND NOT EXISTS (
                       SELECT 1
                         FROM s5_final_decisions d
                        WHERE d.transfer_id = t.id
                   )
                 ON CONFLICT (transfer_id) DO NOTHING
                """, now, now.plusHours(2), now.plusSeconds(30));
    }

    @Transactional
    public int completeResolvedTracking() {
        return jdbc.update("""
                UPDATE s5_inquiry_tracking i
                   SET status = 'COMPLETED',
                       next_attempt_at = NULL
                 WHERE i.status = 'ACTIVE'
                   AND (
                       EXISTS (
                           SELECT 1
                             FROM s5_final_decisions d
                            WHERE d.transfer_id = i.transfer_id
                       )
                       OR EXISTS (
                           SELECT 1
                             FROM transfers t
                            WHERE t.id = i.transfer_id
                              AND t.status IN ('SETTLED', 'FAILED', 'REVERSED', 'RISK_REJECTED')
                       )
                   )
                """);
    }

    @Transactional
    public List<DueInquiry> lockDueBatch(OffsetDateTime now, int limit) {
        int boundedLimit = Math.max(1, Math.min(limit, 100));

        return jdbc.query("""
                SELECT i.transfer_id, i.attempts, i.started_at,
                       i.deadline_at, i.next_attempt_at, i.last_snapshot_at
                  FROM s5_inquiry_tracking i
                 WHERE i.status = 'ACTIVE'
                   AND i.next_attempt_at <= ?
                   AND NOT EXISTS (
                       SELECT 1
                         FROM s5_final_decisions d
                        WHERE d.transfer_id = i.transfer_id
                   )
                 ORDER BY i.next_attempt_at, i.transfer_id
                 LIMIT ?
                 FOR UPDATE OF i SKIP LOCKED
                """, (rs, rowNum) -> new DueInquiry(
                rs.getObject("transfer_id", UUID.class),
                rs.getInt("attempts"),
                rs.getObject("started_at", OffsetDateTime.class),
                rs.getObject("deadline_at", OffsetDateTime.class),
                rs.getObject("next_attempt_at", OffsetDateTime.class),
                rs.getObject("last_snapshot_at", OffsetDateTime.class)
        ), now, boundedLimit);
    }

    @Transactional
    public void recordAttempt(UUID transferId, UUID operationId, UUID messageId, int attemptNo,
                              String commandPayload, OffsetDateTime nextAttemptAt) {
        jdbc.update("""
                INSERT INTO s5_inquiry_attempts (
                    operation_id, message_id, transfer_id,
                    attempt_no, command_payload
                )
                VALUES (?, ?, ?, ?, ?::jsonb)
                """, operationId, messageId, transferId, attemptNo, commandPayload);

        int changed = jdbc.update("""
                UPDATE s5_inquiry_tracking
                   SET attempts = ?,
                       next_attempt_at = ?
                 WHERE transfer_id = ?
                   AND status = 'ACTIVE'
                   AND attempts = ?
                """, attemptNo, nextAttemptAt, transferId, attemptNo - 1);

        if (changed != 1)
            throw new IllegalStateException("S5 inquiry tracking changed while recording attempt for " + transferId);
    }

    public Optional<InquiryAttempt> findAttempt(UUID operationId) {
        return jdbc.query("""
                SELECT operation_id, message_id, transfer_id, attempt_no,
                       command_payload::text, status
                  FROM s5_inquiry_attempts
                 WHERE operation_id = ?
                """, (rs, rowNum) -> new InquiryAttempt(
                rs.getObject("operation_id", UUID.class),
                rs.getObject("message_id", UUID.class),
                rs.getObject("transfer_id", UUID.class),
                rs.getInt("attempt_no"),
                rs.getString("command_payload"),
                rs.getString("status")
        ), operationId).stream().findFirst();
    }

    @Transactional
    public boolean recordResult(UUID operationId, UUID resultMessageId, String resultPayload) {
        return jdbc.update("""
                UPDATE s5_inquiry_attempts
                   SET status = 'REPLIED',
                       result_message_id = ?,
                       result_payload = ?::jsonb,
                       responded_at = now()
                 WHERE operation_id = ?
                   AND status = 'PENDING'
                """, resultMessageId, resultPayload, operationId) == 1;
    }

    public boolean isSnapshotOlder(UUID transferId, OffsetDateTime updatedAt) {
        Boolean older = jdbc.queryForObject("""
                SELECT last_snapshot_at IS NOT NULL
                       AND last_snapshot_at > ?
                  FROM s5_inquiry_tracking
                 WHERE transfer_id = ?
                """, Boolean.class, updatedAt, transferId);
        return Boolean.TRUE.equals(older);
    }

    @Transactional
    public void updateSnapshotTime(UUID transferId, OffsetDateTime updatedAt) {
        jdbc.update("""
                UPDATE s5_inquiry_tracking
                   SET last_snapshot_at =
                       CASE
                           WHEN last_snapshot_at IS NULL OR last_snapshot_at < ?
                           THEN ?
                           ELSE last_snapshot_at
                       END
                 WHERE transfer_id = ?
                   AND status IN ('ACTIVE', 'ESCALATED')
                """, updatedAt, updatedAt, transferId);
    }

    @Transactional
    public void complete(UUID transferId) {
        jdbc.update("""
                UPDATE s5_inquiry_tracking
                   SET status = 'COMPLETED',
                       next_attempt_at = NULL
                 WHERE transfer_id = ?
                   AND status = 'ACTIVE'
                """, transferId);
    }

    @Transactional
    public boolean escalate(UUID transferId, String reason) {
        return jdbc.update("""
                UPDATE s5_inquiry_tracking
                   SET status = 'ESCALATED',
                       next_attempt_at = NULL,
                       escalated_at = now(),
                       escalation_reason = ?
                 WHERE transfer_id = ?
                   AND status = 'ACTIVE'
                """, reason, transferId) == 1;
    }

    public record DueInquiry(
            UUID transferId,
            int attempts,
            OffsetDateTime startedAt,
            OffsetDateTime deadlineAt,
            OffsetDateTime nextAttemptAt,
            OffsetDateTime lastSnapshotAt) {}

    public record InquiryAttempt(
            UUID operationId,
            UUID messageId,
            UUID transferId,
            int attemptNo,
            String commandPayload,
            String status) {}
}
