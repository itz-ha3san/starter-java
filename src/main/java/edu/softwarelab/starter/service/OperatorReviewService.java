package edu.softwarelab.starter.service;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.UUID;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import edu.softwarelab.starter.domain.Transfer;
import edu.softwarelab.starter.domain.TransferEvent;
import edu.softwarelab.starter.domain.TransferEventType;
import edu.softwarelab.starter.domain.TransferRepository;
import edu.softwarelab.starter.domain.TransferStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Operator review workflow for escalated transfers ({@code COMPENSATION_STUCK}
 * and {@code S5_INQUIRY_ESCALATED}). Provides listing, safe retry scheduling,
 * and explicit manual closure while respecting database state-transition rules.
 */
@Service
public class OperatorReviewService {

    private static final Logger log = LoggerFactory.getLogger(OperatorReviewService.class);
    private static final String S2_RELEASE_TOPIC = "lab.s3.s2.command.funds.release.v3";

    private static final Set<TransferStatus> TERMINAL_STATUSES = Set.of(
            TransferStatus.SETTLED,
            TransferStatus.FAILED,
            TransferStatus.REVERSED,
            TransferStatus.RISK_REJECTED
    );

    private static final Set<TransferStatus> S5_RETRYABLE_STATUSES = Set.of(
            TransferStatus.FUNDS_RESERVED,
            TransferStatus.CLEARING,
            TransferStatus.EXECUTING
    );

    private final JdbcTemplate jdbc;
    private final TransferRepository transfers;
    private final ObjectMapper objectMapper;

    public OperatorReviewService(JdbcTemplate jdbc,
                                 TransferRepository transfers,
                                 ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.transfers = transfers;
        this.objectMapper = objectMapper;
    }

    public List<EscalatedTransfer> listEscalations(int limit) {
        if (limit < 1 || limit > TransferHistoryPagination.MAX_LIMIT) {
            throw new IllegalArgumentException(
                    "limit must be between 1 and " + TransferHistoryPagination.MAX_LIMIT);
        }
        return jdbc.query("""
                WITH latest_escalation AS (
                    SELECT DISTINCT ON (e.transfer_id)
                           e.transfer_id,
                           e.event_type,
                           e.payload::text AS payload,
                           e.occurred_at
                      FROM transfer_events e
                     WHERE e.event_type IN ('COMPENSATION_STUCK', 'S5_INQUIRY_ESCALATED')
                     ORDER BY e.transfer_id, e.occurred_at DESC, e.id DESC
                ),
                escalation_counts AS (
                    SELECT transfer_id, COUNT(*)::int AS escalation_count
                      FROM transfer_events
                     WHERE event_type IN ('COMPENSATION_STUCK', 'S5_INQUIRY_ESCALATED')
                     GROUP BY transfer_id
                )
                SELECT t.id,
                       t.status,
                       t.is_internal,
                       le.event_type,
                       le.occurred_at,
                       le.payload,
                       ec.escalation_count
                  FROM transfers t
                  JOIN latest_escalation le ON le.transfer_id = t.id
                  JOIN escalation_counts ec ON ec.transfer_id = t.id
                 WHERE t.status NOT IN ('SETTLED', 'FAILED', 'REVERSED', 'RISK_REJECTED')
                 ORDER BY le.occurred_at DESC, t.id
                 LIMIT ?
                """, (rs, rowNum) -> new EscalatedTransfer(
                rs.getObject("id", UUID.class),
                TransferStatus.valueOf(rs.getString("status")),
                rs.getBoolean("is_internal"),
                rs.getString("event_type"),
                rs.getObject("occurred_at", OffsetDateTime.class),
                rs.getString("payload"),
                rs.getInt("escalation_count")
        ), limit);
    }

    @Transactional
    public OperatorActionResult retryEscalatedTransfer(UUID transferId, String reason) {
        String cleanReason = requireReason(reason);
        Transfer transfer = requireNonTerminalEscalated(transferId);

        int s5InquiriesRequeued = 0;
        if (S5_RETRYABLE_STATUSES.contains(transfer.status())) {
            s5InquiriesRequeued = jdbc.update("""
                    UPDATE s5_inquiry_tracking
                       SET status = 'ACTIVE',
                           attempts = 0,
                           next_attempt_at = now(),
                           deadline_at = now() + interval '2 hours',
                           escalated_at = NULL,
                           escalation_reason = NULL,
                           updated_at = now()
                     WHERE transfer_id = ?
                       AND status = 'ESCALATED'
                    """, transferId);
        }

        int outboxRequeued = jdbc.update("""
                UPDATE outbox_messages
                   SET available_at = now(),
                       last_error = NULL
                 WHERE aggregate_id = ?
                   AND topic = ?
                   AND status = 'PENDING'
                """, transferId, S2_RELEASE_TOPIC);

        int restOperationsRefreshed = jdbc.update("""
                UPDATE s2_rest_operations
                   SET status = 'PENDING',
                       updated_at = now()
                 WHERE transfer_id = ?
                   AND operation = 'RELEASE'
                   AND status = 'UNKNOWN'
                """, transferId);

        if (s5InquiriesRequeued == 0 && outboxRequeued == 0 && restOperationsRefreshed == 0) {
            throw new InvalidOperatorActionException(
                    "No retryable escalation work found for transfer " + transferId
                            + " in status " + transfer.status());
        }

        log.info("Operator queued retry for transfer={} status={} s5_inquiries={} outbox={} rest_ops={} reason={}",
                transferId, transfer.status(), s5InquiriesRequeued, outboxRequeued,
                restOperationsRefreshed, cleanReason);

        return new OperatorActionResult(
                transferId,
                "RETRY_QUEUED",
                transfer.status(),
                cleanReason,
                OffsetDateTime.now(ZoneOffset.UTC)
        );
    }

    @Transactional
    public OperatorActionResult closeEscalatedTransfer(UUID transferId,
                                                       TransferStatus outcome,
                                                       String reason) {
        String cleanReason = requireReason(reason);
        if (outcome != TransferStatus.FAILED && outcome != TransferStatus.REVERSED) {
            throw new IllegalArgumentException("outcome must be FAILED or REVERSED");
        }
        Transfer transfer = requireNonTerminalEscalated(transferId);

        // Enforce DB transition rules: non-COMPENSATING states that cannot jump
        // directly to the requested terminal status must pass through COMPENSATING.
        boolean needsCompensatingHop = transfer.status() == TransferStatus.CLEARING
                || (outcome == TransferStatus.REVERSED && (transfer.status() == TransferStatus.HOLDING
                        || transfer.status() == TransferStatus.FUNDS_RESERVED
                        || transfer.status() == TransferStatus.EXECUTING));
        if (needsCompensatingHop) {
            jdbc.update("""
                    UPDATE transfers
                       SET status = 'COMPENSATING',
                           version = version + 1,
                           updated_at = now()
                     WHERE id = ? AND status = ?
                    """, transferId, transfer.status().name());
        } else if (transfer.status() == TransferStatus.RISK_CHECKING
                || transfer.status() == TransferStatus.RISK_MANUAL_REVIEW
                || transfer.status() == TransferStatus.RISK_APPROVED
                || transfer.status() == TransferStatus.HOLD_FAILED
                || transfer.status() == TransferStatus.PENDING) {
            if (outcome == TransferStatus.REVERSED) {
                throw new InvalidOperatorActionException(
                        "Transfer in status " + transfer.status() + " can only be closed as FAILED");
            }
        }

        int updated = jdbc.update("""
                UPDATE transfers
                   SET status = ?,
                       version = version + 1,
                       updated_at = now()
                 WHERE id = ?
                   AND status NOT IN ('SETTLED', 'FAILED', 'REVERSED', 'RISK_REJECTED')
                """, outcome.name(), transferId);
        if (updated != 1) {
            throw new InvalidOperatorActionException(
                    "Transfer " + transferId + " could not be closed from status " + transfer.status());
        }

        jdbc.update("""
                UPDATE s5_inquiry_tracking
                   SET status = 'COMPLETED',
                       next_attempt_at = NULL,
                       escalated_at = NULL,
                       updated_at = now()
                 WHERE transfer_id = ?
                   AND status IN ('ACTIVE', 'ESCALATED')
                """, transferId);

        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        TransferEventType eventType = outcome == TransferStatus.REVERSED
                ? TransferEventType.TRANSFER_REVERSED
                : TransferEventType.TRANSFER_FAILED;
        transfers.saveEvent(new TransferEvent(
                UUID.randomUUID(),
                transferId,
                eventType,
                serializePayload(Map.of(
                        "source", "OPERATOR_REVIEW",
                        "previous_status", transfer.status().name(),
                        "outcome", outcome.name(),
                        "reason", cleanReason)),
                now
        ));

        log.warn("Operator manually closed escalated transfer={} from={} to={} reason={}",
                transferId, transfer.status(), outcome, cleanReason);

        return new OperatorActionResult(transferId, "CLOSED", outcome, cleanReason, now);
    }

    private Transfer requireNonTerminalEscalated(UUID transferId) {
        Transfer transfer = transfers.findById(transferId)
                .orElseThrow(() -> new NoSuchElementException("Transfer not found: " + transferId));
        if (TERMINAL_STATUSES.contains(transfer.status())) {
            throw new InvalidOperatorActionException(
                    "Transfer " + transferId + " is already in terminal status " + transfer.status());
        }
        Integer escalationCount = jdbc.queryForObject("""
                SELECT COUNT(*)::int
                  FROM transfer_events
                 WHERE transfer_id = ?
                   AND event_type IN ('COMPENSATION_STUCK', 'S5_INQUIRY_ESCALATED')
                """, Integer.class, transferId);
        if (escalationCount == null || escalationCount == 0) {
            throw new InvalidOperatorActionException(
                    "Transfer " + transferId + " does not have an operator escalation event");
        }
        return transfer;
    }

    private static String requireReason(String reason) {
        if (reason == null || reason.isBlank()) {
            throw new IllegalArgumentException("reason is required");
        }
        String trimmed = reason.trim();
        if (trimmed.length() > 500) {
            throw new IllegalArgumentException("reason must be at most 500 characters");
        }
        return trimmed;
    }

    private String serializePayload(Map<String, Object> payload) {
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Could not serialize operator review event payload", ex);
        }
    }

    public record EscalatedTransfer(
            UUID transferId,
            TransferStatus status,
            boolean internal,
            String latestEventType,
            OffsetDateTime escalatedAt,
            String latestPayloadJson,
            int escalationCount) {}

    public record OperatorActionResult(
            UUID transferId,
            String action,
            TransferStatus status,
            String reason,
            OffsetDateTime recordedAt) {}

    public static final class InvalidOperatorActionException extends RuntimeException {
        public InvalidOperatorActionException(String message) {
            super(message);
        }
    }
}
