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
import edu.softwarelab.starter.integration.s1.S1TransferRecheckService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Database-only transaction for applying a callback after all required remote
 * checks have completed. No network request is performed while holding the
 * transfer row lock or callback transaction.
 */
@Service
public class S4ManualRiskDecisionTransactionService {
    private final TransferRepository transferRepository;
    private final ObjectMapper objectMapper;

    public S4ManualRiskDecisionTransactionService(TransferRepository transferRepository,
                                                   ObjectMapper objectMapper) {
        this.transferRepository = transferRepository;
        this.objectMapper = objectMapper;
    }

    /**
     * Read-only idempotency preflight. It avoids repeating the remote S1 call
     * for an already-applied delivery/decision or for a known conflicting
     * decision. The authoritative checks are repeated under the DB lock in
     * apply(); a concurrent delivery racing this preflight is still safe.
     */
    public Preflight preflight(UUID transactionId, UUID deliveryId,
                               S4ManualRiskDecisionRequest request) {
        if (transactionId == null || deliveryId == null || request == null
                || request.transactionId() == null || request.decisionId() == null
                || request.evaluatedAt() == null
                || !isAllowedDecision(request.decision())
                || request.reasons() == null || request.reasons().isEmpty()
                || !transactionId.equals(request.transactionId())) {
            throw new IllegalArgumentException("Callback transaction and decision fields must match the transfer");
        }

        String hash = payloadHash(request);
        var existingDelivery = transferRepository.findReviewDecisionByDeliveryId(deliveryId);
        if (existingDelivery.isPresent()) {
            ReviewDecisionRecord existing = existingDelivery.get();
            if (existing.transactionId().equals(transactionId)
                    && existing.payloadHash().equals(hash)) {
                return Preflight.completed(outcome(existing.applicationStatus()));
            }
            throw new S4ManualRiskDecisionService.IdempotencyKeyReusedException();
        }

        var existingDecision = transferRepository.findReviewDecisionByDecisionId(request.decisionId());
        if (existingDecision.isPresent()) {
            ReviewDecisionRecord existing = existingDecision.get();
            boolean sameDecision = existing.transactionId().equals(transactionId)
                    && existing.payloadHash().equals(hash);
            if (sameDecision && "APPLIED".equals(existing.applicationStatus())) {
                return Preflight.completed(S4ManualRiskDecisionService.Outcome.DUPLICATE);
            }
            // A previously seen decision id that is late or contradictory
            // must be audited by apply(), but it must not trigger another
            // remote revalidation before that audit is recorded.
            return Preflight.withoutRevalidation();
        }
        return Preflight.proceed();
    }

    @Transactional
    public S4ManualRiskDecisionService.Outcome apply(
            UUID transactionId,
            UUID deliveryId,
            S4ManualRiskDecisionRequest request,
            String correlationId,
            Long expectedSnapshotVersion,
            S1TransferRecheckService.RevalidationResult revalidation) {
        if (transactionId == null || deliveryId == null || request == null
                || request.transactionId() == null || request.decisionId() == null
                || request.evaluatedAt() == null || !isAllowedDecision(request.decision())
                || request.reasons() == null || request.reasons().isEmpty()
                || !transactionId.equals(request.transactionId())) {
            throw new IllegalArgumentException("Callback transaction and decision fields must match the transfer");
        }

        // All callback idempotency checks and the transfer transition are
        // serialized in one PostgreSQL transaction.
        transferRepository.lockReviewDelivery(deliveryId);
        String payloadHash = payloadHash(request);

        var existingDelivery = transferRepository.findReviewDecisionByDeliveryId(deliveryId);
        if (existingDelivery.isPresent()) {
            ReviewDecisionRecord existing = existingDelivery.get();
            if (existing.transactionId().equals(transactionId)
                    && existing.payloadHash().equals(payloadHash)) {
                return outcome(existing.applicationStatus());
            }
            throw new S4ManualRiskDecisionService.IdempotencyKeyReusedException();
        }

        Transfer transfer = transferRepository.findByIdForUpdate(transactionId)
                .orElseThrow(() -> new NoSuchElementException("Transfer not found: " + transactionId));

        // S1 was called outside the transaction. If the transfer changed while
        // that request was in flight, ask S4 to retry rather than applying a
        // decision against a stale account snapshot.
        if (expectedSnapshotVersion != null
                && transfer.version() != expectedSnapshotVersion.longValue()) {
            return S4ManualRiskDecisionService.Outcome.NOT_READY;
        }

        var existingDecision = transferRepository.findReviewDecisionByDecisionId(request.decisionId());
        if (existingDecision.isPresent()) {
            ReviewDecisionRecord existing = existingDecision.get();
            boolean sameDecision = existing.transactionId().equals(transactionId)
                    && existing.payloadHash().equals(payloadHash);
            if (sameDecision && "APPLIED".equals(existing.applicationStatus())) {
                return S4ManualRiskDecisionService.Outcome.DUPLICATE;
            }
            if (sameDecision && "LATE".equals(existing.applicationStatus())) {
                transferRepository.saveReviewDecision(record(
                        transactionId, deliveryId, request, payloadHash, "LATE"));
                return S4ManualRiskDecisionService.Outcome.LATE;
            }

            transferRepository.saveReviewDecision(record(
                    transactionId, deliveryId, request, payloadHash, "CONFLICT"));
            appendEvent(transfer, TransferEventType.RISK_REVIEW_DECISION_CONFLICT,
                    eventPayload(deliveryId, request, "DECISION_ID_REUSED", correlationId, null));
            return S4ManualRiskDecisionService.Outcome.CONFLICT;
        }

        // A callback may race the commit of the initial S4 result. Do not
        // poison delivery_id; HTTP 503 asks S4 to retry with the same identity.
        if (transfer.status() == TransferStatus.RISK_CHECKING
                && transfer.riskDecisionId() == null) {
            return S4ManualRiskDecisionService.Outcome.NOT_READY;
        }

        boolean matchingAssessment = request.decisionId().equals(transfer.riskDecisionId())
                && ("REVIEW".equals(transfer.riskDecision())
                    || "MANUAL_REVIEW".equals(transfer.riskDecision()));
        if (!matchingAssessment || transfer.status() != TransferStatus.RISK_MANUAL_REVIEW) {
            transferRepository.saveReviewDecision(record(
                    transactionId, deliveryId, request, payloadHash, "CONFLICT"));
            appendEvent(transfer, TransferEventType.RISK_REVIEW_DECISION_CONFLICT,
                    eventPayload(deliveryId, request, "TRANSFER_NOT_WAITING_FOR_THIS_REVIEW", correlationId, null));
            return S4ManualRiskDecisionService.Outcome.CONFLICT;
        }

        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        OffsetDateTime deadline = transfer.reviewDeadlineAt();
        if (deadline == null) {
            transferRepository.saveReviewDecision(record(
                    transactionId, deliveryId, request, payloadHash, "CONFLICT"));
            appendEvent(transfer, TransferEventType.RISK_REVIEW_DECISION_CONFLICT,
                    eventPayload(deliveryId, request, "REVIEW_DEADLINE_MISSING", correlationId, null));
            return S4ManualRiskDecisionService.Outcome.CONFLICT;
        }
        if (now.isAfter(deadline) || request.evaluatedAt().isAfter(deadline)) {
            transferRepository.saveReviewDecision(record(
                    transactionId, deliveryId, request, payloadHash, "LATE"));
            appendEvent(transfer, TransferEventType.RISK_REVIEW_DECISION_LATE,
                    eventPayload(deliveryId, request, "REVIEW_DEADLINE_EXPIRED", correlationId, null));
            return S4ManualRiskDecisionService.Outcome.LATE;
        }

        boolean approvedByOperator = "APPROVE".equals(request.decision());
        // When S1 offers only the customer-token transfer-check contract, an
        // asynchronous S4 callback cannot revalidate current account state:
        // it has no customer token and S3 must not retain one. The initial
        // account-check remains the authoritative S1 check for this flow.
        boolean revalidationDenied = approvedByOperator
                && revalidation != null
                && revalidation.performed()
                && !revalidation.eligible();

        TransferStatus nextStatus = approvedByOperator && !revalidationDenied
                ? TransferStatus.RISK_APPROVED
                : TransferStatus.RISK_REJECTED;

        transferRepository.saveReviewDecision(record(
                transactionId, deliveryId, request, payloadHash, "APPLIED"));
        boolean changed = transferRepository.updateStatus(
                transactionId, nextStatus, transfer.version());
        if (!changed) {
            throw new IllegalStateException("Transfer changed while applying S4 review decision");
        }

        if (revalidationDenied) {
            appendEvent(transfer, TransferEventType.S1_TRANSFER_REVALIDATION_REJECTED,
                    eventPayload(deliveryId, request, "S1_REVALIDATION_REJECTED", correlationId, revalidation));
        } else {
            appendEvent(transfer, TransferEventType.RISK_REVIEW_DECISION_RECEIVED,
                    eventPayload(deliveryId, request, nextStatus.name(), correlationId, revalidation));
        }
        return S4ManualRiskDecisionService.Outcome.APPLIED;
    }

    private static boolean isAllowedDecision(String decision) {
        return "APPROVE".equals(decision) || "REJECT".equals(decision);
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
                                String outcome, String correlationId,
                                S1TransferRecheckService.RevalidationResult revalidation) {
        try {
            var payload = new java.util.LinkedHashMap<String, Object>();
            payload.put("delivery_id", deliveryId);
            payload.put("decision_id", request.decisionId());
            payload.put("transaction_id", request.transactionId());
            payload.put("decision", request.decision());
            payload.put("evaluated_at", request.evaluatedAt());
            payload.put("reasons", request.reasons());
            payload.put("outcome", outcome);
            payload.put("correlation_id", correlationId == null ? "" : correlationId);
            if (revalidation != null && revalidation.performed()) {
                payload.put("s1_revalidation", revalidation.eligible() ? "PASSED" : "REJECTED");
                payload.put("s1_reason_code", revalidation.reasonCode());
                payload.put("s1_checked_at", revalidation.checkedAt());
            } else if ("APPROVE".equals(request.decision())) {
                payload.put("s1_revalidation", "NOT_AVAILABLE_IN_AGREED_PROVIDER_CONTRACT");
            }
            payload.put("financial_action", "NONE");
            return objectMapper.writeValueAsString(payload);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Could not serialize S4 review audit event", ex);
        }
    }

    public record Preflight(S4ManualRiskDecisionService.Outcome completedOutcome,
                            boolean skipRevalidation) {
        static Preflight completed(S4ManualRiskDecisionService.Outcome outcome) {
            return new Preflight(outcome, true);
        }
        static Preflight withoutRevalidation() {
            return new Preflight(null, true);
        }
        static Preflight proceed() {
            return new Preflight(null, false);
        }
    }

    private static S4ManualRiskDecisionService.Outcome outcome(String applicationStatus) {
        return switch (applicationStatus) {
            case "APPLIED" -> S4ManualRiskDecisionService.Outcome.DUPLICATE;
            case "LATE" -> S4ManualRiskDecisionService.Outcome.LATE;
            default -> S4ManualRiskDecisionService.Outcome.CONFLICT;
        };
    }
}
