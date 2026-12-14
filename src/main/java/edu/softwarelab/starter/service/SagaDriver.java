package edu.softwarelab.starter.service;

import java.util.List;

import edu.softwarelab.starter.domain.SagaDriverRepository;
import edu.softwarelab.starter.domain.S2HoldOperationRepository;
import edu.softwarelab.starter.domain.S2Transport;
import edu.softwarelab.starter.domain.S2TransportSelectionRepository;
import edu.softwarelab.starter.domain.SagaStepRepository;
import edu.softwarelab.starter.domain.SagaStepRepository.SagaStep;
import edu.softwarelab.starter.domain.Transfer;
import edu.softwarelab.starter.domain.TransferStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Repairs missing durable Saga commands from the persisted transfer state.
 * The state transition/result handlers remain authoritative; this Driver only
 * ensures that a required command exists in the transactional outbox.
 */
@Service
public class SagaDriver {
    private static final Logger log = LoggerFactory.getLogger(SagaDriver.class);
    private static final int BATCH_SIZE = 50;

    private final SagaDriverRepository candidates;
    private final SagaStepRepository steps;
    private final S2CommandPublisher s2Commands;
    private final SagaCommandService sagaCommands;
    private final S2HoldOperationRepository legacyRestHoldOperations;
    private final S2TransportSelectionRepository transportSelections;

    @Autowired
    public SagaDriver(SagaDriverRepository candidates,
                      SagaStepRepository steps,
                      S2CommandPublisher s2Commands,
                      SagaCommandService sagaCommands,
                      S2HoldOperationRepository legacyRestHoldOperations,
                      S2TransportSelectionRepository transportSelections) {
        this.candidates = candidates;
        this.steps = steps;
        this.s2Commands = s2Commands;
        this.sagaCommands = sagaCommands;
        this.legacyRestHoldOperations = legacyRestHoldOperations;
        this.transportSelections = transportSelections;
    }

    public SagaDriver(SagaDriverRepository candidates,
                      SagaStepRepository steps,
                      S2CommandPublisher s2Commands,
                      SagaCommandService sagaCommands,
                      S2HoldOperationRepository legacyRestHoldOperations) {
        this(candidates, steps, s2Commands, sagaCommands, legacyRestHoldOperations, null);
    }

    /** Backward-compatible constructor for focused unit tests. */
    public SagaDriver(SagaDriverRepository candidates,
                      SagaStepRepository steps,
                      S2CommandPublisher s2Commands,
                      SagaCommandService sagaCommands) {
        this(candidates, steps, s2Commands, sagaCommands, null, null);
    }

    private boolean isRestPinned(java.util.UUID transferId) {
        if (transportSelections != null
                && transportSelections.findOrDefaultKafka(transferId) == S2Transport.REST) return true;
        return legacyRestHoldOperations != null
                && legacyRestHoldOperations.existsByTransferId(transferId);
    }

    /**
     * The row locks, Saga-step creation and outbox inserts share one database
     * transaction. If any command cannot be persisted, the entire batch rolls
     * back and the next scheduled pass can safely retry it.
     */
    @Scheduled(fixedDelayString = "${s3.saga.poll-interval-ms:500}")
    @Transactional
    public void drive() {
        repairHolding();
        repairExecuting();
        repairCompensating();
    }

    private void repairHolding() {
        for (Transfer transfer : candidates.claimByStatus(TransferStatus.HOLDING, BATCH_SIZE)) {
            if (isRestPinned(transfer.id())) continue;
            if (missingCommandPayload(transfer, "s2-hold")) {
                s2Commands.publishHoldFunds(transfer);
                log.info("Saga Driver repaired missing Hold command transfer={} correlation_id={}",
                        transfer.id(), transfer.correlationId());
            }
        }
    }

    private void repairExecuting() {
        for (Transfer transfer : candidates.claimByStatus(TransferStatus.EXECUTING, BATCH_SIZE)) {
            if (isRestPinned(transfer.id())) continue;
            if (transfer.isInternal()) {
                if (missingCommandPayload(transfer, "s2-internal-transfer")) {
                    s2Commands.publishExecuteInternalTransfer(transfer);
                    log.info("Saga Driver repaired missing internal Execute command transfer={} correlation_id={}",
                            transfer.id(), transfer.correlationId());
                }
            } else {
                // Current external flow normally enters CLEARING after the Hold
                // result. This branch is retained for persisted EXECUTING rows
                // created by the earlier external-flow contract. The message id
                // is deterministic, so repeated recovery cannot double-dispatch.
                if (!candidates.outboxMessageExists(
                        sagaCommands.messageId("s5-external-transfer", transfer.id()))) {
                    sagaCommands.enqueueExternalTransfer(transfer);
                    log.info("Saga Driver repaired missing external Execute command transfer={} correlation_id={}",
                            transfer.id(), transfer.correlationId());
                }
            }
        }
    }

    private void repairCompensating() {
        for (Transfer transfer : candidates.claimByStatus(TransferStatus.COMPENSATING, BATCH_SIZE)) {
            if (isRestPinned(transfer.id())) continue;
            if (missingCommandPayload(transfer, "s2-release")) {
                s2Commands.publishReleaseFunds(transfer);
                log.info("Saga Driver repaired missing Release command transfer={} correlation_id={}",
                        transfer.id(), transfer.correlationId());
            }
            // Delivery retry/backoff and the fifth-failure COMPENSATION_STUCK
            // escalation are already owned by OutboxRepository (KAN-41). The
            // Driver does not create a new operation_id or a second retry policy.
        }
    }

    private boolean missingCommandPayload(Transfer transfer, String step) {
        return steps.find(transfer.id(), step)
                .map(SagaStep::commandPayload)
                .isEmpty();
    }
}
