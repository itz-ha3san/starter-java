package edu.softwarelab.starter.service;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import edu.softwarelab.starter.domain.S2HoldOperationRepository;
import edu.softwarelab.starter.domain.S2RestOperationRepository;
import edu.softwarelab.starter.domain.S2RestOperationRepository.RestOperation;
import edu.softwarelab.starter.domain.S2Transport;
import edu.softwarelab.starter.domain.S2TransportSelectionRepository;
import edu.softwarelab.starter.domain.Transfer;
import edu.softwarelab.starter.domain.TransferRepository;
import edu.softwarelab.starter.domain.TransferStatus;
import edu.softwarelab.starter.integration.s2.S2RestOperationsClient;
import edu.softwarelab.starter.integration.s2.S2RestOperationsClient.CaptureResponse;
import edu.softwarelab.starter.integration.s2.S2RestOperationsClient.HoldResponse;
import edu.softwarelab.starter.integration.s2.S2RestOperationsClient.JournalEntryResponse;
import edu.softwarelab.starter.integration.s2.S2RestOperationsClient.S2RestMutationRejectedException;
import edu.softwarelab.starter.integration.s2.S2RestOperationsClient.S2RestOutcomeUnknownException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * Drives the REST branch of the existing transfer Saga. It reuses the normal
 * transfer statuses, the same persisted REST operation rows and the existing
 * S5 command/outbox flow; it does not create a parallel state machine.
 *
 * <p>All provider HTTP calls are made after transactional state changes have
 * committed. A scheduled pass repairs crashes between provider success and the
 * local status transition by replaying the same persisted operation identity.
 */
@Service
public class S2RestSagaCoordinator {
    private static final Logger log = LoggerFactory.getLogger(S2RestSagaCoordinator.class);
    private static final int BATCH_SIZE = 50;

    private final TransferRepository transfers;
    private final S2TransportSelectionRepository transportSelections;
    private final S2HoldOperationRepository holdOperations;
    private final S2RestOperationRepository restOperations;
    private final S2HoldReservationService holds;
    private final S2RestMutationService mutations;
    private final S2RestSagaStateService sagaState;

    public S2RestSagaCoordinator(TransferRepository transfers,
                                 S2TransportSelectionRepository transportSelections,
                                 S2HoldOperationRepository holdOperations,
                                 S2RestOperationRepository restOperations,
                                 S2HoldReservationService holds,
                                 S2RestMutationService mutations,
                                 S2RestSagaStateService sagaState) {
        this.transfers = transfers;
        this.transportSelections = transportSelections;
        this.holdOperations = holdOperations;
        this.restOperations = restOperations;
        this.holds = holds;
        this.mutations = mutations;
        this.sagaState = sagaState;
    }

    /** Starts the selected REST Saga after the transport pin has committed. */
    public boolean startHold(UUID transferId) {
        requireRest(transferId);
        return driveTransfer(transferId);
    }

    @Scheduled(fixedDelayString = "${s2.rest.saga.recovery-poll-interval-ms:5000}", scheduler = "s2RestRecoveryScheduler")
    public void recoverPending() {
        List<UUID> transferIds = transportSelections.findRestRecoveryCandidates(BATCH_SIZE);
        for (UUID transferId : transferIds) {
            try {
                driveTransfer(transferId);
            } catch (RuntimeException ex) {
                try {
                    sagaState.recordUnknown(transferId, "RECOVERY", "UNEXPECTED_RECOVERY_FAILURE");
                } catch (RuntimeException auditFailure) {
                    ex.addSuppressed(auditFailure);
                }
                log.warn("S2 REST Saga remains unresolved transfer={}", transferId, ex);
            }
        }
    }

    private boolean driveTransfer(UUID transferId) {
        if (transportSelections.findOrDefaultKafka(transferId) != S2Transport.REST) return false;
        Transfer transfer = transfers.findById(transferId).orElse(null);
        if (transfer == null || isTerminal(transfer.status())) return false;

        switch (transfer.status()) {
            case RISK_APPROVED, HOLDING -> {
                try {
                    if (!holds.reserve(transferId)) return false;
                } catch (edu.softwarelab.starter.integration.s2.S2RestHoldClient.S2HoldRejectedException ex) {
                    log.info("S2 REST Hold was definitively rejected transfer={} status={}",
                            transferId, ex.httpStatus());
                    return false;
                } catch (edu.softwarelab.starter.integration.s2.S2RestHoldClient.S2HoldAuthenticationException
                         | edu.softwarelab.starter.integration.s2.S2RestHoldClient.S2HoldOutcomeUnknownException ex) {
                    log.warn("S2 REST Hold remains unresolved transfer={}", transferId, ex);
                    return false;
                }
                sagaState.afterHold(transferId);
                Transfer afterHold = transfers.findById(transferId).orElse(null);
                if (afterHold == null) return false;
                if (afterHold.isInternal() && afterHold.status() == TransferStatus.EXECUTING) {
                    return captureInternal(afterHold);
                }
                return true; // External flow continues through the existing S5 Kafka outbox.
            }
            case FUNDS_RESERVED -> {
                sagaState.afterHold(transferId);
                Transfer afterHold = transfers.findById(transferId).orElse(null);
                if (afterHold != null && afterHold.isInternal()
                        && afterHold.status() == TransferStatus.EXECUTING) {
                    return captureInternal(afterHold);
                }
                return true;
            }
            case EXECUTING -> {
                if (!transfer.isInternal()) return false;
                return captureInternal(transfer);
            }
            case CLEARING -> {
                if (transfer.isInternal()) return false;
                String decision = transportSelections.findS5FinalDecision(transferId).orElse(null);
                if ("SETTLED".equals(decision)) return captureExternal(transfer);
                if ("FAILED".equals(decision)) {
                    sagaState.beginExternalCompensation(transferId, "S5 authoritative Inquiry status=FAILED");
                    Transfer compensating = transfers.findById(transferId).orElse(null);
                    return compensating != null && release(compensating);
                }
                return false; // Accepted/processing S5 results are not final.
            }
            case COMPENSATING -> {
                if (!transfer.isInternal()) {
                    String decision = transportSelections.findS5FinalDecision(transferId).orElse(null);
                    if (!"FAILED".equals(decision)) return false;
                }
                return release(transfer);
            }
            default -> {
                return false;
            }
        }
    }

    private boolean captureInternal(Transfer transfer) {
        if (transfer.destAccountId() == null) {
            sagaState.recordUnknown(transfer.id(), "CAPTURE", "DESTINATION_ACCOUNT_ID_MISSING");
            return false;
        }
        try {
            recoverBeforeReplay(transfer.id(), "CAPTURE");
            CaptureResponse response = mutations.capture(transfer.id(), holdId(transfer.id()),
                    transfer.destAccountId(), true, transfer.description(), transfer.correlationId());
            return sagaState.markCaptured(transfer.id(), holdId(transfer.id()), response.entry().entryId());
        } catch (S2RestMutationRejectedException ex) {
            // The adapter only exposes this exception for provider-confirmed no-effect codes.
            sagaState.beginInternalCompensation(transfer.id(), ex.httpStatus() + ":" + ex.code());
            Transfer compensating = transfers.findById(transfer.id()).orElse(null);
            return compensating != null && release(compensating);
        } catch (S2RestOutcomeUnknownException ex) {
            sagaState.recordUnknown(transfer.id(), "CAPTURE", ex.getMessage());
            return false;
        } catch (RuntimeException ex) {
            sagaState.recordUnknown(transfer.id(), "CAPTURE", "RESULT_PERSISTENCE_OR_VALIDATION_UNKNOWN");
            log.warn("S2 REST internal Capture remains unresolved transfer={}", transfer.id(), ex);
            return false;
        }
    }

    private boolean captureExternal(Transfer transfer) {
        try {
            recoverBeforeReplay(transfer.id(), "CAPTURE");
            CaptureResponse response = mutations.capture(transfer.id(), holdId(transfer.id()),
                    null, false, transfer.description(), transfer.correlationId());
            return sagaState.markCaptured(transfer.id(), holdId(transfer.id()), response.entry().entryId());
        } catch (S2RestMutationRejectedException ex) {
            // S5 already declared the external transfer SETTLED: never release or reverse automatically.
            sagaState.recordStuck(transfer.id(), "CAPTURE", ex.httpStatus() + ":" + ex.code()
                    + "; S5 is SETTLED, manual reconciliation is required");
            return false;
        } catch (S2RestOutcomeUnknownException ex) {
            sagaState.recordUnknown(transfer.id(), "CAPTURE", ex.getMessage());
            return false;
        } catch (RuntimeException ex) {
            sagaState.recordUnknown(transfer.id(), "CAPTURE", "RESULT_PERSISTENCE_OR_VALIDATION_UNKNOWN");
            log.warn("S2 REST external Capture remains unresolved transfer={}", transfer.id(), ex);
            return false;
        }
    }

    private boolean release(Transfer transfer) {
        var hold = holdOperations.findByTransferId(transfer.id()).orElse(null);
        if (hold == null || hold.holdId() == null) {
            sagaState.recordUnknown(transfer.id(), "RELEASE", "PERSISTED_HOLD_ID_MISSING");
            return false;
        }
        try {
            recoverBeforeReplay(transfer.id(), "RELEASE");
            String reason = transfer.isInternal()
                    ? "S2 REST Capture was definitively rejected before posting"
                    : "S5 authoritative Inquiry confirmed FAILED";
            HoldResponse response = mutations.release(
                    transfer.id(), hold.holdId(), transfer.correlationId(), reason);
            return sagaState.markReleased(transfer.id(), response.holdId());
        } catch (S2RestMutationRejectedException ex) {
            sagaState.recordStuck(transfer.id(), "RELEASE", ex.httpStatus() + ":" + ex.code());
            return false;
        } catch (S2RestOutcomeUnknownException ex) {
            sagaState.recordUnknown(transfer.id(), "RELEASE", ex.getMessage());
            return false;
        } catch (RuntimeException ex) {
            sagaState.recordUnknown(transfer.id(), "RELEASE", "RESULT_PERSISTENCE_OR_VALIDATION_UNKNOWN");
            log.warn("S2 REST Release remains unresolved transfer={}", transfer.id(), ex);
            return false;
        }
    }

    /**
     * Inquiry 404 is not a definitive failure. The mutation service leaves the
     * row UNKNOWN and the following call replays the exact persisted key/body.
     * Invalid or mismatched receipts throw UNKNOWN and stop this pass.
     */
    private void recoverBeforeReplay(UUID transferId, String operation) {
        RestOperation persisted = restOperations.find(transferId, operation).orElse(null);
        if (persisted == null || (!"PENDING".equals(persisted.status())
                && !"UNKNOWN".equals(persisted.status()))) return;
        RestOperation recovered = mutations.recoverOperation(transferId, operation);
        if ("UNKNOWN".equals(recovered.status())
                && recovered.lastError() != null
                && !"INQUIRY_NOT_FOUND_OR_NOT_COMMITTED".equals(recovered.lastError())) {
            throw new S2RestOutcomeUnknownException("S2 " + operation
                    + " inquiry did not safely establish the prior result");
        }
    }

    private UUID holdId(UUID transferId) {
        return holdOperations.findByTransferId(transferId)
                .map(hold -> hold.holdId())
                .orElseThrow(() -> new S2RestOutcomeUnknownException(
                        "Persisted S2 Hold ID is unavailable for transfer " + transferId));
    }

    private void requireRest(UUID transferId) {
        if (transportSelections.findOrDefaultKafka(transferId) != S2Transport.REST) {
            throw new IllegalStateException("Transfer is not pinned to the S2 REST transport: " + transferId);
        }
    }

    private static boolean isTerminal(TransferStatus status) {
        return status == TransferStatus.SETTLED || status == TransferStatus.FAILED
                || status == TransferStatus.REVERSED || status == TransferStatus.RISK_REJECTED
                || status == TransferStatus.HOLD_FAILED;
    }
}
