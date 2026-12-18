package edu.softwarelab.starter.service;

import java.util.List;

import edu.softwarelab.starter.domain.S2TransferReconciliationRepository;
import edu.softwarelab.starter.domain.S2TransferReconciliationRepository.Claim;
import edu.softwarelab.starter.domain.Transfer;
import edu.softwarelab.starter.domain.TransferRepository;
import edu.softwarelab.starter.domain.TransferStatus;
import edu.softwarelab.starter.integration.s2.S2RestOperationsClient;
import edu.softwarelab.starter.integration.s2.S2RestOperationsClient.TransferLedgerState;
import edu.softwarelab.starter.integration.s2.S2RestOperationsClient.TransferOperationsSnapshot;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * Polls S2's primary transfer snapshot for reversals already committed by S6.
 * Inquiry is observational only; errors never trigger Capture, Release or Reverse.
 */
@Service
public class S2TransferReconciliationService {
    private static final Logger log = LoggerFactory.getLogger(S2TransferReconciliationService.class);

    private final S2TransferReconciliationRepository queue;
    private final TransferRepository transfers;
    private final S2RestOperationsClient client;
    private final S2TransferReconciliationStateService stateService;
    private final boolean enabled;
    private final int batchSize;
    private final int leaseSeconds;
    private final long intervalMs;
    private final long backoffBaseMs;
    private final long backoffMaxMs;

    public S2TransferReconciliationService(
            S2TransferReconciliationRepository queue,
            TransferRepository transfers,
            S2RestOperationsClient client,
            S2TransferReconciliationStateService stateService,
            @Value("${s2.transfer-reconciliation.enabled:false}") boolean enabled,
            @Value("${s2.transfer-reconciliation.batch-size:10}") int batchSize,
            @Value("${s2.transfer-reconciliation.lease-seconds:60}") int leaseSeconds,
            @Value("${s2.transfer-reconciliation.interval-ms:300000}") long intervalMs,
            @Value("${s2.transfer-reconciliation.backoff-base-ms:5000}") long backoffBaseMs,
            @Value("${s2.transfer-reconciliation.backoff-max-ms:900000}") long backoffMaxMs) {
        if (batchSize < 1 || batchSize > 100 || leaseSeconds < 10 || leaseSeconds > 600
                || intervalMs < 1_000 || intervalMs > 86_400_000L
                || backoffBaseMs < 100 || backoffMaxMs < backoffBaseMs
                || backoffMaxMs > 86_400_000L) {
            throw new IllegalArgumentException("S2 transfer reconciliation bounds are invalid");
        }
        this.queue = queue;
        this.transfers = transfers;
        this.client = client;
        this.stateService = stateService;
        this.enabled = enabled;
        this.batchSize = batchSize;
        this.leaseSeconds = leaseSeconds;
        this.intervalMs = intervalMs;
        this.backoffBaseMs = backoffBaseMs;
        this.backoffMaxMs = backoffMaxMs;
    }

    @Scheduled(fixedDelayString = "${s2.transfer-reconciliation.poll-interval-ms:30000}")
    public void reconcileDueTransfers() {
        if (!enabled) return;
        List<Claim> claims = queue.claimDue(batchSize, leaseSeconds);
        for (Claim claim : claims) {
            try {
                reconcileOne(claim);
            } catch (RuntimeException ex) {
                // A failed persistence operation must not stop the rest of the bounded batch.
                log.warn("S2 reconciliation worker could not persist its result transfer={}", claim.transferId());
            }
        }
    }

    private void reconcileOne(Claim claim) {
        Transfer transfer = transfers.findById(claim.transferId()).orElse(null);
        if (transfer == null || transfer.status() == TransferStatus.REVERSED
                || transfer.status() == TransferStatus.FAILED) {
            stateService.completeNoLongerSettled(claim);
            return;
        }
        if (transfer.status() != TransferStatus.SETTLED) {
            reschedule(claim, "LOCAL_STATE_NOT_SETTLED");
            return;
        }

        TransferOperationsSnapshot snapshot =
                client.inquireTransferState(transfer.id(), transfer.correlationId());
        if (snapshot.state() == TransferLedgerState.REVERSED) {
            if (!stateService.applyReversedSnapshot(claim, snapshot)) {
                reschedule(claim, "LOCAL_STATE_CHANGED_DURING_INQUIRY");
            }
        } else if (snapshot.state() == TransferLedgerState.CAPTURED) {
            queue.recordObservation(claim, snapshot.state().name(), intervalMs);
        } else {
            // A locally SETTLED transfer must be CAPTURED or REVERSED. No discrepancy
            // authorizes any financial mutation.
            reschedule(claim, "S2_SETTLED_STATE_MISMATCH");
        }
    }

    private void reschedule(Claim claim, String code) {
        long exponent = Math.min(Math.max(0, claim.attemptCount()), 20);
        long scaled;
        try {
            scaled = Math.multiplyExact(backoffBaseMs, 1L << exponent);
        } catch (ArithmeticException ex) {
            scaled = backoffMaxMs;
        }
        queue.recordFailure(claim, code, Math.min(backoffMaxMs, scaled));
    }
}
