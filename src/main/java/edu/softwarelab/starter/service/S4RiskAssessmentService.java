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
import edu.softwarelab.starter.domain.TransferStatus;
import edu.softwarelab.starter.integration.s4.S4RiskAssessmentClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Applies an immutable initial risk assessment returned by S4-RSK.
 *
 * <p>Network I/O is intentionally performed by the outbox dispatcher before
 * entering this transactional service. S4 idempotency then protects retries
 * if this local transaction rolls back after the remote 201 response.
 */
@Service
public class S4RiskAssessmentService {

    private final TransferRepository transferRepository;
    private final ObjectMapper objectMapper;
    private final long reviewTimeoutHours;

    public S4RiskAssessmentService(
            TransferRepository transferRepository,
            ObjectMapper objectMapper,
            @Value("${s3.review.timeout-hours:24}") long reviewTimeoutHours) {
        this.transferRepository = transferRepository;
        this.objectMapper = objectMapper;
        if (reviewTimeoutHours < 1 || reviewTimeoutHours > 24 * 30) {
            throw new IllegalArgumentException("s3.review.timeout-hours must be between 1 and 720");
        }
        this.reviewTimeoutHours = reviewTimeoutHours;
    }

    @Transactional
    public void applyInitialAssessment(S4RiskAssessmentClient.RiskAssessment assessment) {
        if (assessment == null || assessment.transactionId() == null
                || assessment.decisionId() == null || assessment.evaluatedAt() == null) {
            throw new IllegalArgumentException("S4 returned an incomplete initial risk assessment");
        }

        Transfer transfer = transferRepository.findByIdForUpdate(assessment.transactionId())
                .orElseThrow(() -> new IllegalStateException(
                        "S4 returned risk assessment for unknown transfer " + assessment.transactionId()));

        String decision = assessment.decision();
        if (!List.of("APPROVE", "REVIEW", "REJECT").contains(decision)) {
            throw new IllegalArgumentException("S4 returned unsupported decision: " + decision);
        }

        if (transfer.riskDecisionId() != null) {
            if (transfer.riskDecisionId().equals(assessment.decisionId())
                    && decision.equals(transfer.riskDecision())) {
                return; // Local persistence already succeeded; duplicate S4 response.
            }
            throw new IllegalStateException("A different initial S4 decision is already recorded");
        }

        // A late S4 response must never revive a transfer that has already
        // timed out or reached a terminal state.
        if (transfer.status() != TransferStatus.RISK_CHECKING) {
            recordEvent(transfer.id(), TransferEventType.RISK_ASSESSED, Map.of(
                    "decision_id", assessment.decisionId().toString(),
                    "decision", decision,
                    "application", "LATE_IGNORED",
                    "transfer_status", transfer.status().name()));
            return;
        }

        TransferStatus nextStatus = switch (decision) {
            case "APPROVE" -> TransferStatus.RISK_APPROVED;
            case "REJECT" -> TransferStatus.RISK_REJECTED;
            case "REVIEW" -> TransferStatus.RISK_MANUAL_REVIEW;
            default -> throw new IllegalStateException("Unreachable decision state");
        };

        String reason = summarizeReasons(assessment.reasons());
        OffsetDateTime deadline = "REVIEW".equals(decision)
                ? OffsetDateTime.now(ZoneOffset.UTC).plusHours(reviewTimeoutHours)
                : null;

        boolean updated = transferRepository.updateInitialRiskAssessment(
                transfer.id(),
                assessment.decisionId(),
                decision,
                nextStatus,
                reason,
                deadline,
                transfer.version());
        if (!updated) {
            throw new IllegalStateException("Optimistic lock rejected S4 risk result for " + transfer.id());
        }

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("decision_id", assessment.decisionId());
        payload.put("transaction_id", assessment.transactionId());
        payload.put("decision", decision);
        payload.put("evaluated_at", assessment.evaluatedAt());
        payload.put("reasons", assessment.reasons() == null ? List.of() : assessment.reasons());
        payload.put("review_deadline_at", deadline);
        payload.put("next_status", nextStatus.name());
        recordEvent(transfer.id(), TransferEventType.RISK_ASSESSED, payload);
    }

    private static String summarizeReasons(List<S4RiskAssessmentClient.DecisionReason> reasons) {
        if (reasons == null || reasons.isEmpty()) return null;
        StringBuilder summary = new StringBuilder();
        for (S4RiskAssessmentClient.DecisionReason reason : reasons) {
            if (reason == null || reason.code() == null || reason.code().isBlank()) continue;
            if (!summary.isEmpty()) summary.append(',');
            summary.append(reason.code().trim());
        }
        if (summary.isEmpty()) return null;
        return summary.substring(0, Math.min(512, summary.length()));
    }

    private void recordEvent(UUID transferId, TransferEventType type, Object payload) {
        try {
            transferRepository.saveEvent(new TransferEvent(
                    UUID.randomUUID(),
                    transferId,
                    type,
                    objectMapper.writeValueAsString(payload),
                    OffsetDateTime.now(ZoneOffset.UTC)));
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Could not serialize S4 risk event", ex);
        }
    }
}
