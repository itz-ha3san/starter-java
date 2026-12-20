package edu.softwarelab.starter.domain;

import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/**
 * PostgreSQL transactional outbox. Claiming uses SKIP LOCKED so multiple
 * application instances can dispatch concurrently without claiming the same
 * row. Expired PROCESSING leases are reclaimable after a process crash.
 */
@Repository
public class OutboxRepository {

    private final JdbcTemplate jdbc;

    public OutboxRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional
    public void enqueue(UUID messageId, UUID aggregateId, String topic,
                        String messageKey, String payloadJson) {
        jdbc.update("""
                INSERT INTO outbox_messages
                    (id, aggregate_id, topic, message_key, payload, status)
                VALUES (?, ?, ?, ?, ?::jsonb, 'PENDING')
                ON CONFLICT (id) DO NOTHING
                """, messageId, aggregateId, topic, messageKey, payloadJson);
    }

    /**
     * Claims the next eligible outbox rows regardless of destination.
     * Kept for callers that intentionally need the complete outbox stream.
     */
    @Transactional
    public List<OutboxMessage> claimBatch(int batchSize) {
        return claimBatch(batchSize, "", null);
    }

    /**
     * Claims only rows for one destination. S4 REST work uses this method so
     * its bounded worker pool cannot compete with or reorder Kafka commands.
     */
    @Transactional
    public List<OutboxMessage> claimBatchForTopic(int batchSize, String topic) {
        if (topic == null || topic.isBlank()) {
            throw new IllegalArgumentException("Outbox topic is required");
        }
        return claimBatch(batchSize, "AND topic = ?", topic);
    }

    /**
     * Claims all eligible rows except one destination. The existing Kafka
     * dispatcher excludes the S4 REST topic, which has its own worker pool.
     */
    @Transactional
    public List<OutboxMessage> claimBatchExcludingTopic(int batchSize, String excludedTopic) {
        if (excludedTopic == null || excludedTopic.isBlank()) {
            throw new IllegalArgumentException("Excluded outbox topic is required");
        }
        return claimBatch(batchSize, "AND topic <> ?", excludedTopic);
    }

    private List<OutboxMessage> claimBatch(int batchSize, String topicPredicate, String topic) {
        if (batchSize < 1) {
            throw new IllegalArgumentException("Outbox batch size must be positive");
        }

        String sql = """
                WITH candidates AS (
                    SELECT id
                      FROM outbox_messages
                     WHERE ((status = 'PENDING' AND available_at <= now())
                        OR (status = 'PROCESSING' AND locked_until < now()))
                       %s
                     ORDER BY created_at, id
                     FOR UPDATE SKIP LOCKED
                     LIMIT ?
                )
                UPDATE outbox_messages o
                   SET status = 'PROCESSING',
                       attempts = o.attempts + 1,
                       locked_until = now() + interval '30 seconds'
                  FROM candidates c
                 WHERE o.id = c.id
                RETURNING o.id, o.topic, o.message_key, o.payload::text, o.attempts
                """.formatted(topicPredicate);

        Object[] parameters = topic == null
                ? new Object[]{batchSize}
                : new Object[]{topic, batchSize};
        return jdbc.query(sql, (rs, rowNum) -> new OutboxMessage(
                rs.getObject("id", UUID.class),
                rs.getString("topic"),
                rs.getString("message_key"),
                rs.getString("payload"),
                rs.getInt("attempts")
        ), parameters);
    }

    /**
     * Records the first actual dispatch start, not batch-claim time. The
     * attempts predicate fences off a stale batch item after its lease was
     * reclaimed by another dispatcher.
     */
    @Transactional
    public boolean markDispatchStarted(UUID id, int expectedAttempt) {
        int rows = jdbc.update("""
                UPDATE outbox_messages
                   SET first_attempted_at = COALESCE(first_attempted_at, clock_timestamp())
                 WHERE id = ?
                   AND status = 'PROCESSING'
                   AND attempts = ?
                   AND locked_until >= now()
                """, id, expectedAttempt);
        return rows == 1;
    }

    /**
     * Compatibility method for callers without a claimed-attempt token.
     * Dispatchers must use the attempt-fenced overload.
     */
    @Transactional
    public void markPublished(UUID id) {
        jdbc.update("""
                UPDATE outbox_messages
                   SET status = 'PUBLISHED',
                       published_at = now(),
                       locked_until = NULL,
                       last_error = NULL
                 WHERE id = ? AND status = 'PROCESSING'
                """, id);
    }

    /**
     * Completes only the exact attempt that owns the current PROCESSING lease.
     * A late response from an expired/reclaimed worker must never complete the
     * newer worker's lease.
     */
    @Transactional
    public boolean markPublished(UUID id, int expectedAttempt) {
        int rows = jdbc.update("""
                UPDATE outbox_messages
                   SET status = 'PUBLISHED',
                       published_at = now(),
                       locked_until = NULL,
                       last_error = NULL
                 WHERE id = ?
                   AND status = 'PROCESSING'
                   AND attempts = ?
                   AND locked_until >= now()
                """, id, expectedAttempt);
        return rows == 1;
    }

    /**
     * Compatibility method for non-dispatch callers. Dispatchers must supply
     * the claimed attempt so stale workers cannot alter a newer lease.
     */
    @Transactional
    public void markFailed(UUID id, String error) {
        markFailedInternal(id, error, null);
    }

    /**
     * Returns false when this attempt no longer owns the processing lease.
     */
    @Transactional
    public boolean markFailed(UUID id, String error, int expectedAttempt) {
        return markFailedInternal(id, error, expectedAttempt);
    }

    private boolean markFailedInternal(UUID id, String error, Integer expectedAttempt) {
        String safeError = error == null ? "Unknown Kafka publishing error" : error;
        String attemptPredicate = expectedAttempt == null
                ? ""
                : "AND attempts = ? AND locked_until >= now()";
        String sql = """
                UPDATE outbox_messages
                   SET status = 'PENDING',
                       -- Full-jitter style exponential delay capped at five minutes.
                       -- Financial commands stay durable and are never auto-dropped
                       -- after an arbitrary retry count.
                       available_at = now() + make_interval(secs =>
                           GREATEST(1, floor(random() * LEAST(300, power(2, LEAST(attempts, 8))))::integer)),
                       locked_until = NULL,
                       last_error = left(?, 2000)
                 WHERE id = ? AND status = 'PROCESSING'
                """ + attemptPredicate;
        int changed = expectedAttempt == null
                ? jdbc.update(sql, safeError, id)
                : jdbc.update(sql, safeError, id, expectedAttempt);
        if (changed != 1) {
            return false; // A stale/duplicate failure callback must not count twice.
        }

        // Tie failed Release delivery attempts back to the durable Saga step.
        // This is intentionally a separate operational counter from the outbox
        // delivery count: the step remains non-terminal until S2 confirms RELEASED.
        List<Integer> sagaAttempts = jdbc.query("""
                UPDATE saga_steps s
                   SET attempts = s.attempts + 1,
                       last_error = left(?, 2000)
                  FROM outbox_messages o
                 WHERE o.id = ?
                   AND o.aggregate_id = s.transfer_id
                   AND o.topic = 'lab.s3.s2.command.funds.release.v3'
                   AND s.step = 's2-release'
                RETURNING s.attempts
                """, (rs, rowNum) -> rs.getInt("attempts"), safeError, id);
        if (!sagaAttempts.isEmpty() && sagaAttempts.get(0) == 5) {
            UUID transferId = jdbc.queryForObject(
                    "SELECT aggregate_id FROM outbox_messages WHERE id = ?",
                    UUID.class, id);
            String payload = """
                    {"reason":"S2_RELEASE_DELIVERY_RETRY_THRESHOLD_EXCEEDED",
                     "attempts":5,
                     "action":"OPERATOR_REVIEW_REQUIRED",
                     "retry_policy":"CONTINUE_WITH_EXPONENTIAL_BACKOFF"}
                    """;
            jdbc.update("""
                    INSERT INTO transfer_events (id, transfer_id, event_type, payload, occurred_at)
                    VALUES (?, ?, 'COMPENSATION_STUCK', ?::jsonb, now())
                    """, UUID.randomUUID(), transferId, payload);
        }
        return true;
    }

}
