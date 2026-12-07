package edu.softwarelab.starter.service;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import edu.softwarelab.starter.domain.Transfer;
import edu.softwarelab.starter.domain.TransferEvent;
import edu.softwarelab.starter.domain.TransferEventType;
import edu.softwarelab.starter.domain.TransferRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Observes unanswered S4 risk checks without treating them as actual manual
 * reviews, and expires only reviews created by an explicit S4 REVIEW result.
 * Each sweep claims rows with SKIP LOCKED and commits the audit event together
 * in the same PostgreSQL transaction.
 *
 * <p>A timeout observation does not mutate transfer state or fabricate an S4
 * review decision. The durable HTTP outbox remains responsible for retrying the
 * same S4 request/idempotency key. This service never issues a financial
 * Hold, Execute, Release, Capture or Reverse command.
 */
@Service
public class RiskAssessmentTimeoutService {

    private final TransferRepository transferRepository;
    private final ObjectMapper objectMapper;
    private final long riskTimeoutSeconds;
    private final long reviewTimeoutHours;
    private final int batchSize;

    public RiskAssessmentTimeoutService(
            TransferRepository transferRepository,
            ObjectMapper objectMapper,
            @Value("${s3.risk-assessment.timeout-seconds:10}") long riskTimeoutSeconds,
            @Value("${s3.review.timeout-hours:24}") long reviewTimeoutHours,
            @Value("${s3.review.timeout-batch-size:50}") int batchSize) {
        this.transferRepository = transferRepository;
        this.objectMapper = objectMapper;
        if (riskTimeoutSeconds < 1 || riskTimeoutSeconds > 24 * 60 * 60) {
            throw new IllegalArgumentException(
                    "s3.risk-assessment.timeout-seconds must be between 1 and 86400");
        }
        if (reviewTimeoutHours < 1 || reviewTimeoutHours > 24 * 30) {
            throw new IllegalArgumentException("s3.review.timeout-hours must be between 1 and 720");
        }
        if (batchSize < 1 || batchSize > 200) {
            throw new IllegalArgumentException("s3.review.timeout-batch-size must be between 1 and 200");
        }
        this.riskTimeoutSeconds = riskTimeoutSeconds;
        this.reviewTimeoutHours = reviewTimeoutHours;
        this.batchSize = batchSize;
    }

    @Transactional
    public SweepResult sweep() {
        return sweepAt(OffsetDateTime.now(ZoneOffset.UTC));
    }

    /**
     * Public clock-controlled entry point for deterministic tests.
     * The caller's transaction holds every SKIP LOCKED row until both the
     * state update and its append-only audit event have committed.
     */
    @Transactional
    public SweepResult sweepAt(OffsetDateTime now) {
        if (now == null) throw new IllegalArgumentException("sweep instant is required");

        List<Transfer> timedOut = transferRepository.lockTimedOutRiskChecks(
                now.minusSeconds(riskTimeoutSeconds), batchSize);
        int timedOutCount = 0;
        for (Transfer transfer : timedOut) {
            // A missing S4 response is UNKNOWN, not a human-review decision.
            // S4 only creates a review queue item for an explicit REVIEW result.
            // Keep the transfer in RISK_CHECKING so the durable HTTP outbox can
            // retry the same request/idempotency key and a late, valid S4 result
            // can still be applied by S4RiskAssessmentService.
            recordEvent(transfer.id(), TransferEventType.RISK_ASSESSMENT_TIMEOUT, Map.of(
                    "reason_code", "S4_ASSESSMENT_TIMEOUT_NO_RESPONSE",
                    "observed_at", now,
                    "next_status", TransferStatus.RISK_CHECKING.name(),
                    "review_created", false,
                    "recovery_action", "RETRY_OUTBOX_WITH_SAME_IDEMPOTENCY_KEY",
                    "financial_action", "NONE"), now);
            timedOutCount++;
        }

        List<Transfer> expired = transferRepository.lockExpiredManualReviews(now, batchSize);
        int expiredCount = 0;
        for (Transfer transfer : expired) {
            if (transferRepository.markManualReviewExpired(
                    transfer.id(), now, transfer.version())) {
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("reason_code", "REVIEW_EXPIRED");
                payload.put("expired_at", now);
                payload.put("review_deadline_at", transfer.reviewDeadlineAt());
                payload.put("review_reason", transfer.reviewReason());
                payload.put("next_status", "FAILED");
                payload.put("operational_referral_required", true);
                payload.put("financial_action", "NONE");
                recordEvent(transfer.id(), TransferEventType.RISK_REVIEW_EXPIRED, payload, now);
                expiredCount++;
            }
        }
        return new SweepResult(timedOutCount, expiredCount);
    }

    private void recordEvent(UUID transferId, TransferEventType type, Object payload,
                              OffsetDateTime occurredAt) {
        try {
            transferRepository.saveEvent(new TransferEvent(
                    UUID.randomUUID(),
                    transferId,
                    type,
                    objectMapper.writeValueAsString(payload),
                    occurredAt));
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Could not serialize risk timeout event " + type, ex);
        }
    }

    public record SweepResult(int timedOutRiskChecks, int expiredManualReviews) { }
}
