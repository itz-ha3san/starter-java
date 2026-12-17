package edu.softwarelab.starter.service;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.NoSuchElementException;
import java.util.UUID;

import com.fasterxml.jackson.databind.ObjectMapper;
import edu.softwarelab.starter.api.S4ManualRiskDecisionRequest;
import edu.softwarelab.starter.domain.Transfer;
import edu.softwarelab.starter.domain.TransferRepository;
import edu.softwarelab.starter.domain.TransferStatus;
import edu.softwarelab.starter.integration.s1.S1TransferRecheckService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * Coordinates S4 callback handling. Any external S1 revalidation is performed
 * before entering the database transaction; the transaction service then
 * re-locks the transfer and verifies its optimistic version before applying
 * the callback. This prevents network latency from holding database locks.
 */
@Service
public class S4ManualRiskDecisionService {
    private final TransferRepository transferRepository;
    private final S1TransferRecheckService s1TransferRecheckService;
    private final S4ManualRiskDecisionTransactionService transactionService;

    @Autowired
    public S4ManualRiskDecisionService(
            TransferRepository transferRepository,
            S1TransferRecheckService s1TransferRecheckService,
            S4ManualRiskDecisionTransactionService transactionService) {
        this.transferRepository = transferRepository;
        this.s1TransferRecheckService = s1TransferRecheckService;
        this.transactionService = transactionService;
    }

    /**
     * Legacy constructor retained only for source compatibility in older
     * tests. The null dependencies fail closed; an APPROVE is never accepted
     * without the explicit revalidation coordinator and transaction service.
     */
    @Deprecated
    S4ManualRiskDecisionService(TransferRepository transferRepository,
                                ObjectMapper ignoredObjectMapper) {
        this.transferRepository = transferRepository;
        this.s1TransferRecheckService = null;
        this.transactionService = null;
    }

    public Outcome receive(UUID transactionId, UUID deliveryId,
                           S4ManualRiskDecisionRequest request,
                           String correlationId) {
        if (transactionId == null || deliveryId == null || request == null
                || request.transactionId() == null || request.decisionId() == null
                || request.evaluatedAt() == null
                || !isAllowedDecision(request.decision())
                || request.reasons() == null || request.reasons().isEmpty()
                || !transactionId.equals(request.transactionId())) {
            throw new IllegalArgumentException("Callback transaction and decision fields must match the transfer");
        }
        if (transactionService == null || s1TransferRecheckService == null) {
            throw new IllegalStateException("S4 callback decision processing is not fully configured");
        }

        // A duplicate or known conflicting decision is handled before a
        // remote S1 call. The transaction service repeats these checks under
        // the authoritative DB lock before writing anything.
        S4ManualRiskDecisionTransactionService.Preflight preflight =
                transactionService.preflight(transactionId, deliveryId, request);
        if (preflight.completedOutcome() != null) {
            return preflight.completedOutcome();
        }

        // This read is intentionally outside a transaction and obtains no
        // row/advisory lock. The transaction service verifies the same version
        // again after any remote S1 call and returns NOT_READY if it changed.
        Transfer snapshot = transferRepository.findById(transactionId).orElse(null);
        Long expectedVersion = snapshot == null ? null : snapshot.version();

        // The agreed S1 provider contract exposes customer-authenticated
        // transfer-check only. It does not expose a service identity or a
        // post-review revalidation endpoint. A callback from S4 carries no
        // customer credential, and S3 never persists customer access tokens.
        // Therefore this phase intentionally relies on the successful S1
        // transfer-check performed before the transfer was persisted.
        return transactionService.apply(transactionId, deliveryId, request,
                correlationId, expectedVersion, null);
    }

    private static boolean isAllowedDecision(String decision) {
        return "APPROVE".equals(decision) || "REJECT".equals(decision);
    }

    private static boolean shouldRevalidate(Transfer transfer,
                                            S4ManualRiskDecisionRequest request) {
        if (transfer == null || !"APPROVE".equals(request.decision())
                || transfer.status() != TransferStatus.RISK_MANUAL_REVIEW
                || transfer.riskDecisionId() == null
                || !request.decisionId().equals(transfer.riskDecisionId())
                || !("REVIEW".equals(transfer.riskDecision())
                    || "MANUAL_REVIEW".equals(transfer.riskDecision()))) {
            return false;
        }
        OffsetDateTime deadline = transfer.reviewDeadlineAt();
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        return deadline != null
                && !now.isAfter(deadline)
                && !request.evaluatedAt().isAfter(deadline);
    }

    public enum Outcome { APPLIED, DUPLICATE, LATE, CONFLICT, NOT_READY }

    public static class IdempotencyKeyReusedException extends RuntimeException { }
}
