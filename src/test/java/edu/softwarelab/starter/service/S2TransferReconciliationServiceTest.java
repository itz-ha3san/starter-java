package edu.softwarelab.starter.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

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

class S2TransferReconciliationServiceTest {
    private final UUID transferId = UUID.randomUUID();
    private final UUID correlationId = UUID.randomUUID();
    private final UUID leaseToken = UUID.randomUUID();
    private S2TransferReconciliationRepository queue;
    private TransferRepository transfers;
    private S2RestOperationsClient client;
    private S2TransferReconciliationStateService stateService;
    private S2TransferReconciliationService service;
    private Claim claim;
    private Transfer settled;

    @BeforeEach
    void setUp() {
        queue = mock(S2TransferReconciliationRepository.class);
        transfers = mock(TransferRepository.class);
        client = mock(S2RestOperationsClient.class);
        stateService = mock(S2TransferReconciliationStateService.class);
        claim = new Claim(transferId, leaseToken, 0);
        settled = transfer(TransferStatus.SETTLED);
        service = new S2TransferReconciliationService(queue, transfers, client, stateService,
                true, 10, 60, 300_000, 5_000, 900_000);
    }

    @Test
    void reversedSnapshotDelegatesOnlyLocalStatusUpdateAndDoesNotMutateS2() {
        when(queue.claimDue(10, 60)).thenReturn(List.of(claim));
        when(transfers.findById(transferId)).thenReturn(Optional.of(settled));
        TransferOperationsSnapshot snapshot =
                new TransferOperationsSnapshot(transferId, TransferLedgerState.REVERSED, null);
        when(client.inquireTransferState(transferId, correlationId)).thenReturn(snapshot);
        when(stateService.applyReversedSnapshot(claim, snapshot)).thenReturn(true);

        service.reconcileDueTransfers();

        verify(client).inquireTransferState(transferId, correlationId);
        verify(stateService).applyReversedSnapshot(claim, snapshot);
        verify(queue, never()).recordFailure(any(), anyString(), anyLong());
        verifyNoMoreInteractions(client);
    }

    @Test
    void capturedSnapshotSchedulesAnotherReadOnlyObservation() {
        when(queue.claimDue(10, 60)).thenReturn(List.of(claim));
        when(transfers.findById(transferId)).thenReturn(Optional.of(settled));
        when(client.inquireTransferState(transferId, correlationId))
                .thenReturn(new TransferOperationsSnapshot(transferId, TransferLedgerState.CAPTURED, null));
        service.reconcileDueTransfers();
        verify(queue).recordObservation(claim, "CAPTURED", 300_000);
        verify(stateService, never()).applyReversedSnapshot(any(), any());
    }

    @Test
    void inquiryFailureLeavesTransferPendingForBoundedRetryAndDoesNotMutateS2() {
        when(queue.claimDue(10, 60)).thenReturn(List.of(claim));
        when(transfers.findById(transferId)).thenReturn(Optional.of(settled));
        when(client.inquireTransferState(transferId, correlationId))
                .thenThrow(new S2RestOperationsClient.S2InquiryNotFoundException(
                        "no visible receipt; original request may still commit", null));
        service.reconcileDueTransfers();
        verify(queue).recordFailure(claim, "S2_INQUIRY_OUTCOME_UNKNOWN", 5_000);
        verify(stateService, never()).applyReversedSnapshot(any(), any());
        verifyNoMoreInteractions(client);
    }

    @Test
    void mismatchedProviderStateNeverTriggersReleaseOrReverse() {
        when(queue.claimDue(10, 60)).thenReturn(List.of(claim));
        when(transfers.findById(transferId)).thenReturn(Optional.of(settled));
        when(client.inquireTransferState(transferId, correlationId))
                .thenReturn(new TransferOperationsSnapshot(transferId, TransferLedgerState.RELEASED, null));
        service.reconcileDueTransfers();
        verify(queue).recordFailure(claim, "S2_SETTLED_STATE_MISMATCH", 5_000);
        verify(stateService, never()).applyReversedSnapshot(any(), any());
    }

    @Test
    void disabledReconciliationDoesNotClaimOrCallS2() {
        S2TransferReconciliationService disabled = new S2TransferReconciliationService(
                queue, transfers, client, stateService, false, 10, 60, 300_000, 5_000, 900_000);
        disabled.reconcileDueTransfers();
        verifyNoInteractions(queue, transfers, client, stateService);
    }

    private Transfer transfer(TransferStatus status) {
        var now = java.time.OffsetDateTime.now(java.time.ZoneOffset.UTC);
        return new Transfer(transferId, "001200456789", "001200987654", null,
                UUID.randomUUID(), UUID.randomUUID(), 1_000_000L, "IRR", status,
                true, "reconciliation-test", "idempotency-" + transferId, correlationId,
                "a".repeat(64), "APPROVED", 10, null, now, now, 0L,
                UUID.randomUUID(), UUID.randomUUID(), null, null, null);
    }
}
