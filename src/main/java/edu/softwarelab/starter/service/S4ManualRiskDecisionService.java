package edu.softwarelab.starter.service;

import java.security.MessageDigest;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.UUID;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import edu.softwarelab.starter.api.S4ManualRiskDecisionRequest;
import edu.softwarelab.starter.domain.ReviewDecisionRecord;
import edu.softwarelab.starter.domain.Transfer;
import edu.softwarelab.starter.domain.TransferEvent;
import edu.softwarelab.starter.domain.TransferEventType;
import edu.softwarelab.starter.domain.TransferRepository;
import edu.softwarelab.starter.domain.TransferStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Transactional consumer for S4 US-07 callbacks.
 *
 * <p>One delivery is applied at most once. The initial automated REVIEW and
 * final human decision are stored separately; this service never overwrites
 * the immutable initial risk decision. An APPROVE only moves the transfer to
 * RISK_APPROVED; the Saga can later send the S2 hold and transition to HOLDING.
 * This method itself never moves money or sends a financial command.
 */
@Service
public class S4ManualRiskDecisionService {

    private final TransferRepository transferRepository;
    private final ObjectMapper objectMapper;

    public S4ManualRiskDecisionService(TransferRepository transferRepository,
                                       ObjectMapper objectMapper) {
        this.transferRepository = transferRepository;
        this.objectMapper = objectMapper;
    }

    @Transactional
    public Outcome receive(UUID transactionId, UUID deliveryId,
                           S4ManualRiskDecisionRequest request,
                           String correlationId) {
        if (transactionId == null || request == null || request.transactionId() == null
                || request.decisionId() == null || request.evaluatedAt() == null
                || !transactionId.equals(request.transactionId())) {
            throw new IllegalArgumentException("Callback transaction_id and decision fields must match the transfer path");
        }
        // Acquire a transaction-scoped lock before checking the idempotency
        // record, so concurrent duplicate deliveries cannot race to INSERT.
        transferRepository.lockReviewDelivery(deliveryId);
        String payloadHash = payloadHash(request);

        var existingDelivery = transferRepository.findReviewDecisionByDeliveryId(deliveryId);
        if (existingDelivery.isPresent()) {
            ReviewDecisionRecord existing = existingDelivery.get();
            if (existing.transactionId().equals(transactionId)
                    && existing.payloadHash().equals(payloadHash)) {
                return outcome(existing.applicationStatus());
            }
            throw new IdempotencyKeyReusedException();
        }

        Transfer transfer = transferRepository.findByIdForUpdate(transactionId)
                .orElseThrow(() -> new NoSuchElementException("Transfer not found: " + transactionId));

        var existingDecision = transferRepository.findReviewDecisionByDecisionId(request.decisionId());
        if (existingDecision.isPresent()) {
            ReviewDecisionRecord existing = existingDecision.get();
            boolean sameDecision = existing.transactionId().equals(transactionId)
                    && existing.payloadHash().equals(payloadHash);
            if (sameDecision && "APPLIED".equals(existing.applicationStatus())) {
                // A redelivery with a different delivery_id but the same
                // stable decision_id is still the same logical decision.
                return Outcome.DUPLICATE;
            }
            if (sameDecision && "LATE".equals(existing.applicationStatus())) {
                // Preserve the receipt for a distinct delivery ID while
                // keeping the expired decision audit-only.
                transferRepository.saveReviewDecision(record(
                        transactionId, deliveryId, request, payloadHash, "LATE"));
                return Outcome.LATE;
            }

            // The schema intentionally allows several non-APPLIED receipts
            // for the same decision_id so a contradictory retry is retained.
            transferRepository.saveReviewDecision(record(
                    transactionId, deliveryId, request, payloadHash, "CONFLICT"));
            appendEvent(transfer, TransferEventType.RISK_REVIEW_DECISION_CONFLICT,
                    eventPayload(deliveryId, request, "DECISION_ID_REUSED", correlationId));
            return Outcome.CONFLICT;
        }

        // S4 may deliver its callback immediately after the 201 response,
        // before the REST outbox worker has committed that response locally.
        // Do not poison delivery_id in this transient race: 503 asks S4 to retry.
        if (transfer.status() == TransferStatus.RISK_CHECKING
                && transfer.riskDecisionId() == null) {
            return Outcome.NOT_READY;
        }

        boolean matchingAssessment = request.decisionId().equals(transfer.riskDecisionId())
                && ("REVIEW".equals(transfer.riskDecision())
                    || "MANUAL_REVIEW".equals(transfer.riskDecision()));
        if (!matchingAssessment || transfer.status() != TransferStatus.RISK_MANUAL_REVIEW) {
            transferRepository.saveReviewDecision(record(
                    transactionId, deliveryId, request, payloadHash, "CONFLICT"));
            appendEvent(transfer, TransferEventType.RISK_REVIEW_DECISION_CONFLICT,
                    eventPayload(deliveryId, request, "TRANSFER_NOT_WAITING_FOR_THIS_REVIEW", correlationId));
            return Outcome.CONFLICT;
        }

        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        OffsetDateTime deadline = transfer.reviewDeadlineAt();
        if (deadline == null) {
            // A review without its S3-owned deadline is corrupt/incomplete state.
            // Never fail open by accepting an operator decision without a bounded review window.
            transferRepository.saveReviewDecision(record(
                    transactionId, deliveryId, request, payloadHash, "CONFLICT"));
            appendEvent(transfer, TransferEventType.RISK_REVIEW_DECISION_CONFLICT,
                    eventPayload(deliveryId, request, "REVIEW_DEADLINE_MISSING", correlationId));
            return Outcome.CONFLICT;
        }
        boolean late = now.isAfter(deadline) || request.evaluatedAt().isAfter(deadline);
        if (late) {
            transferRepository.saveReviewDecision(record(
                    transactionId, deliveryId, request, payloadHash, "LATE"));
            appendEvent(transfer, TransferEventType.RISK_REVIEW_DECISION_LATE,
                    eventPayload(deliveryId, request, "REVIEW_DEADLINE_EXPIRED", correlationId));
            return Outcome.LATE;
        }

        TransferStatus nextStatus = "APPROVE".equals(request.decision())
                ? TransferStatus.RISK_APPROVED
                : TransferStatus.RISK_REJECTED;

        // Persist delivery identity and transfer state in the same DB
        // transaction. If either write fails, S4's at-least-once retry is safe.
        transferRepository.saveReviewDecision(record(
                transactionId, deliveryId, request, payloadHash, "APPLIED"));
        boolean changed = transferRepository.updateStatus(
                transactionId, nextStatus, transfer.version());
        if (!changed) {
            throw new IllegalStateException("Transfer changed while applying S4 review decision");
        }
        appendEvent(transfer, TransferEventType.RISK_REVIEW_DECISION_RECEIVED,
                eventPayload(deliveryId, request, nextStatus.name(), correlationId));
        return Outcome.APPLIED;
    }

    private ReviewDecisionRecord record(UUID transactionId, UUID deliveryId,
                                        S4ManualRiskDecisionRequest request,
                                        String payloadHash, String status) {
        try {
            return new ReviewDecisionRecord(
                    deliveryId, request.decisionId(), transactionId, request.decision(),
                    request.evaluatedAt().withOffsetSameInstant(ZoneOffset.UTC),
                    objectMapper.writeValueAsString(request.reasons()),
                    payloadHash, status, OffsetDateTime.now(ZoneOffset.UTC));
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Could not serialize S4 review reasons", ex);
        }
    }

    private String payloadHash(S4ManualRiskDecisionRequest request) {
        try {
            // Records have a stable component order. Hash the canonical DTO
            // representation, not the raw JSON bytes, so key order/whitespace
            // differences do not turn an identical retry into a conflict.
            byte[] canonical = objectMapper.writeValueAsBytes(request);
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(canonical));
        } catch (Exception ex) {
            throw new IllegalStateException("Could not fingerprint S4 review callback", ex);
        }
    }

    private void appendEvent(Transfer transfer, TransferEventType type, String payload) {
        transferRepository.saveEvent(new TransferEvent(
                UUID.randomUUID(), transfer.id(), type, payload, OffsetDateTime.now(ZoneOffset.UTC)));
    }

    private String eventPayload(UUID deliveryId, S4ManualRiskDecisionRequest request,
                                String outcome, String correlationId) {
        try {
            return objectMapper.writeValueAsString(Map.of(
                    "delivery_id", deliveryId,
                    "decision_id", request.decisionId(),
                    "transaction_id", request.transactionId(),
                    "decision", request.decision(),
                    "evaluated_at", request.evaluatedAt(),
                    "reasons", request.reasons(),
                    "outcome", outcome,
                    "correlation_id", correlationId == null ? "" : correlationId));
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Could not serialize S4 review audit event", ex);
        }
    }

    private static Outcome outcome(String applicationStatus) {
        return switch (applicationStatus) {
            case "APPLIED" -> Outcome.DUPLICATE;
            case "LATE" -> Outcome.LATE;
            default -> Outcome.CONFLICT;
        };
    }

    public enum Outcome { APPLIED, DUPLICATE, LATE, CONFLICT, NOT_READY }

    public static class IdempotencyKeyReusedException extends RuntimeException { }
}
