package edu.softwarelab.starter.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.util.Optional;
import java.util.UUID;

import com.fasterxml.jackson.databind.ObjectMapper;
import edu.softwarelab.starter.domain.S2TransferReconciliationRepository;
import edu.softwarelab.starter.domain.S2TransferReconciliationRepository.Claim;
import edu.softwarelab.starter.domain.Transfer;
import edu.softwarelab.starter.domain.TransferRepository;
import edu.softwarelab.starter.domain.TransferStatus;
import edu.softwarelab.starter.integration.s2.S2RestOperationsClient;
import edu.softwarelab.starter.integration.s2.S2RestOperationsClient.TransferLedgerState;
import edu.softwarelab.starter.integration.s2.S2RestOperationsClient.TransferOperationsSnapshot;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class S2TransferReconciliationStateServiceTest {
    private final UUID transferId = UUID.randomUUID();
    private final UUID leaseToken = UUID.randomUUID();
    private TransferRepository transfers;
    private S2TransferReconciliationRepository queue;
    private S2TransferReconciliationStateService service;
    private Transfer settled;

    @BeforeEach
    void setUp() {
        transfers = mock(TransferRepository.class);
        queue = mock(S2TransferReconciliationRepository.class);
        service = new S2TransferReconciliationStateService(transfers, queue, new ObjectMapper());
        var now = java.time.OffsetDateTime.now(java.time.ZoneOffset.UTC);
        settled = new Transfer(transferId, "001200456789", "001200987654", null,
                UUID.randomUUID(), UUID.randomUUID(), 1_000_000L, "IRR", TransferStatus.SETTLED,
                true, "reconciliation-state-test", "idempotency-" + transferId, UUID.randomUUID(),
                "a".repeat(64), "APPROVED", 10, null, now, now, 7L,
                UUID.randomUUID(), UUID.randomUUID(), null, null, null);
    }

    @Test
    void appliesOnlySettledToReversedAndWritesAuditInSameServiceTransaction() {
        Claim claim = new Claim(transferId, leaseToken, 0);
        TransferOperationsSnapshot snapshot =
                new TransferOperationsSnapshot(transferId, TransferLedgerState.REVERSED, null);
        when(transfers.findByIdForUpdate(transferId)).thenReturn(Optional.of(settled));
        when(transfers.markReversedFromS2Inquiry(transferId, 7L)).thenReturn(true);
        assertTrue(service.applyReversedSnapshot(claim, snapshot));
        verify(transfers).markReversedFromS2Inquiry(transferId, 7L);
        verify(transfers).saveEvent(argThat(event ->
                event.eventType() == edu.softwarelab.starter.domain.TransferEventType.TRANSFER_REVERSED
                        && event.transferId().equals(transferId)
                        && event.payload().contains("S2_TRANSFER_OPERATIONS_INQUIRY")));
        verify(queue).complete(claim);
    }

    @Test
    void alreadyReversedSnapshotIsIdempotentAndDoesNotDuplicateAudit() {
        Claim claim = new Claim(transferId, leaseToken, 0);
        Transfer reversed = new Transfer(transferId, settled.sourceAccountNumber(),
                settled.destAccountNumber(), settled.destIban(), settled.sourceAccountId(),
                settled.destAccountId(), settled.amount(), settled.currency(), TransferStatus.REVERSED,
                settled.isInternal(), settled.description(), settled.idempotencyKey(),
                settled.correlationId(), settled.requestHash(), settled.riskDecision(), settled.riskScore(),
                settled.externalReference(), settled.createdAt(), settled.updatedAt(), settled.version(),
                settled.ownerId(), settled.riskDecisionId(), settled.reviewReason(),
                settled.reviewDeadlineAt(), settled.failureReason());
        when(transfers.findByIdForUpdate(transferId)).thenReturn(Optional.of(reversed));
        assertTrue(service.applyReversedSnapshot(claim,
                new TransferOperationsSnapshot(transferId, TransferLedgerState.REVERSED, null)));
        verify(queue).complete(claim);
        verify(transfers, never()).saveEvent(any());
        verify(transfers, never()).markReversedFromS2Inquiry(any(), anyLong());
    }

    @Test
    void refusesToApplyReversedSnapshotWhenLocalTransferIsNotSettled() {
        Claim claim = new Claim(transferId, leaseToken, 0);
        Transfer executing = new Transfer(transferId, settled.sourceAccountNumber(),
                settled.destAccountNumber(), settled.destIban(), settled.sourceAccountId(),
                settled.destAccountId(), settled.amount(), settled.currency(), TransferStatus.EXECUTING,
                settled.isInternal(), settled.description(), settled.idempotencyKey(),
                settled.correlationId(), settled.requestHash(), settled.riskDecision(), settled.riskScore(),
                settled.externalReference(), settled.createdAt(), settled.updatedAt(), settled.version(),
                settled.ownerId(), settled.riskDecisionId(), settled.reviewReason(),
                settled.reviewDeadlineAt(), settled.failureReason());
        when(transfers.findByIdForUpdate(transferId)).thenReturn(Optional.of(executing));
        assertFalse(service.applyReversedSnapshot(claim,
                new TransferOperationsSnapshot(transferId, TransferLedgerState.REVERSED, null)));
        verify(queue, never()).complete(claim);
        verify(transfers, never()).markReversedFromS2Inquiry(any(), anyLong());
        verify(transfers, never()).saveEvent(any());
    }
}
