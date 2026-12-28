package edu.softwarelab.starter.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Periodically purges expired auxiliary messaging rows in bounded batches so
 * operational tables do not grow unboundedly.
 *
 * <p>Safety invariants:
 * <ul>
 *   <li>Only {@code PUBLISHED} outbox rows past retention are deleted;
 *       {@code PENDING}, {@code PROCESSING}, and {@code FAILED} commands are never touched.</li>
 *   <li>Only {@code processed_messages} rows belonging to terminal transfers
 *       ({@code SETTLED}, {@code FAILED}, {@code REVERSED}, {@code RISK_REJECTED})
 *       past retention are deleted, so active sagas stay protected from replay.</li>
 *   <li>Append-only audit/snapshot tables with immutable DB triggers
 *       ({@code transfer_events}, {@code idempotency_responses}, {@code processed_events})
 *       are intentionally untouched by this job.</li>
 * </ul>
 */
@Service
public class DataRetentionService {

    private static final Logger log = LoggerFactory.getLogger(DataRetentionService.class);

    private final JdbcTemplate jdbc;
    private final boolean enabled;
    private final int outboxRetentionDays;
    private final int processedMessagesRetentionDays;
    private final int batchSize;

    public DataRetentionService(
            JdbcTemplate jdbc,
            @Value("${s3.retention.enabled:true}") boolean enabled,
            @Value("${s3.retention.outbox-days:14}") int outboxRetentionDays,
            @Value("${s3.retention.processed-messages-days:30}") int processedMessagesRetentionDays,
            @Value("${s3.retention.batch-size:500}") int batchSize) {
        if (outboxRetentionDays < 1) {
            throw new IllegalArgumentException("s3.retention.outbox-days must be at least 1");
        }
        if (processedMessagesRetentionDays < 1) {
            throw new IllegalArgumentException("s3.retention.processed-messages-days must be at least 1");
        }
        if (batchSize < 1 || batchSize > 10_000) {
            throw new IllegalArgumentException("s3.retention.batch-size must be between 1 and 10000");
        }
        this.jdbc = jdbc;
        this.enabled = enabled;
        this.outboxRetentionDays = outboxRetentionDays;
        this.processedMessagesRetentionDays = processedMessagesRetentionDays;
        this.batchSize = batchSize;
    }

    @Scheduled(fixedDelayString = "${s3.retention.cleanup-interval-ms:3600000}")
    @Transactional
    public RetentionCleanupResult cleanupExpiredRows() {
        if (!enabled) {
            return new RetentionCleanupResult(0, 0);
        }
        int deletedOutbox = purgePublishedOutbox();
        int deletedInbox = purgeTerminalProcessedMessages();
        if (deletedOutbox > 0 || deletedInbox > 0) {
            log.info("Retention cleanup removed published_outbox={} processed_messages={}",
                    deletedOutbox, deletedInbox);
        }
        return new RetentionCleanupResult(deletedOutbox, deletedInbox);
    }

    int purgePublishedOutbox() {
        return jdbc.update("""
                WITH expired AS (
                    SELECT id
                      FROM outbox_messages
                     WHERE status = 'PUBLISHED'
                       AND published_at IS NOT NULL
                       AND published_at < now() - make_interval(days => ?)
                     ORDER BY published_at, id
                     LIMIT ?
                )
                DELETE FROM outbox_messages o
                 USING expired e
                 WHERE o.id = e.id
                """, outboxRetentionDays, batchSize);
    }

    int purgeTerminalProcessedMessages() {
        return jdbc.update("""
                WITH expired AS (
                    SELECT pm.consumer_name, pm.message_id
                      FROM processed_messages pm
                      JOIN transfers t ON t.id = pm.transfer_id
                     WHERE t.status IN ('SETTLED', 'FAILED', 'REVERSED', 'RISK_REJECTED')
                       AND pm.processed_at < now() - make_interval(days => ?)
                     ORDER BY pm.processed_at, pm.consumer_name, pm.message_id
                     LIMIT ?
                )
                DELETE FROM processed_messages pm
                 USING expired e
                 WHERE pm.consumer_name = e.consumer_name
                   AND pm.message_id = e.message_id
                """, processedMessagesRetentionDays, batchSize);
    }

    public record RetentionCleanupResult(int deletedOutboxRows, int deletedProcessedMessageRows) {}
}
