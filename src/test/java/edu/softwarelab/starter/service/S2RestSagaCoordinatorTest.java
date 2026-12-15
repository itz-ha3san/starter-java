package edu.softwarelab.starter.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

import edu.softwarelab.starter.domain.S2HoldOperationRepository;
import edu.softwarelab.starter.domain.S2HoldOperationRepository.HoldOperation;
import edu.softwarelab.starter.domain.S2RestOperationRepository;
import edu.softwarelab.starter.domain.S2Transport;
import edu.softwarelab.starter.domain.S2TransportSelectionRepository;
import edu.softwarelab.starter.domain.Transfer;
import edu.softwarelab.starter.domain.TransferRepository;
import edu.softwarelab.starter.domain.TransferStatus;
import edu.softwarelab.starter.integration.s2.S2RestOperationsClient;
import edu.softwarelab.starter.integration.s2.S2RestHoldClient;
import edu.softwarelab.starter.integration.s2.S2RestOperationsClient.CaptureResponse;
import edu.softwarelab.starter.integration.s2.S2RestOperationsClient.HoldResponse;
import edu.softwarelab.starter.integration.s2.S2RestOperationsClient.JournalEntryResponse;
import edu.softwarelab.starter.integration.s2.S2RestOperationsClient.Money;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class S2RestSagaCoordinatorTest {
    private static final UUID TRANSFER_ID = UUID.randomUUID();
    private static final UUID SOURCE_ID = UUID.randomUUID();
    private static final UUID DESTINATION_ID = UUID.randomUUID();
    private static final UUID CORRELATION_ID = UUID.randomUUID();
    private static final UUID HOLD_ID = UUID.randomUUID();
    private static final UUID ENTRY_ID = UUID.randomUUID();

    private TransferRepository transfers;
    private S2TransportSelectionRepository selections;
    private S2HoldOperationRepository holdOperations;
    private S2RestOperationRepository restOperations;
    private S2HoldReservationService holds;
    private S2RestMutationService mutations;
    private S2RestSagaStateService sagaState;
    private S2RestSagaCoordinator coordinator;
    private HoldOperation appliedHold;
    private HoldResponse released;
    private CaptureResponse captured;

    @BeforeEach
    void setUp() {
        transfers = mock(TransferRepository.class);
        selections = mock(S2TransportSelectionRepository.class);
        holdOperations = mock(S2HoldOperationRepository.class);
        restOperations = mock(S2RestOperationRepository.class);
        holds = mock(S2HoldReservationService.class);
        mutations = mock(S2RestMutationService.class);
        sagaState = mock(S2RestSagaStateService.class);
        coordinator = new S2RestSagaCoordinator(transfers, selections, holdOperations,
                restOperations, holds, mutations, sagaState);

        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        appliedHold = new HoldOperation(TRANSFER_ID, TRANSFER_ID + ":hold",
                "{\"account_id\":\"" + SOURCE_ID + "\"}", "APPLIED", HOLD_ID, "{}",
                null, now, now);
        HoldResponse capturedHold = new HoldResponse(HOLD_ID, SOURCE_ID,
                new Money(2_500_000L, "IRR"), "CAPTURED", TRANSFER_ID,
                now.plusMinutes(15), ENTRY_ID, now, now);
        HoldResponse releasedHold = new HoldResponse(HOLD_ID, SOURCE_ID,
                new Money(2_500_000L, "IRR"), "RELEASED", TRANSFER_ID,
                now.plusMinutes(15), null, now, now);
        JournalEntryResponse entry = new JournalEntryResponse(ENTRY_ID, 1L, "TRANSFER_INTERNAL",
                "TRANSFER", TRANSFER_ID, "transfer", new Money(2_500_000L, "IRR"),
                now, now.toLocalDate(), null, false, CORRELATION_ID.toString(), java.util.List.of());
        captured = new CaptureResponse(capturedHold, entry);
        released = releasedHold;
    }

    @Test
    void internalRestSagaContinuesFromHoldToCaptureAndSettlesOnlyAfterCapture() {
        Transfer approved = transfer(TransferStatus.RISK_APPROVED, true);
        Transfer executing = transfer(TransferStatus.EXECUTING, true);
        when(selections.findOrDefaultKafka(TRANSFER_ID)).thenReturn(S2Transport.REST);
        when(transfers.findById(TRANSFER_ID)).thenReturn(Optional.of(approved), Optional.of(executing));
        when(holds.reserve(TRANSFER_ID)).thenReturn(true);
        when(sagaState.afterHold(TRANSFER_ID)).thenReturn(TransferStatus.EXECUTING);
        when(holdOperations.findByTransferId(TRANSFER_ID)).thenReturn(Optional.of(appliedHold));
        when(mutations.capture(TRANSFER_ID, HOLD_ID, DESTINATION_ID, true,
                approved.description(), CORRELATION_ID)).thenReturn(captured);
        when(sagaState.markCaptured(TRANSFER_ID, HOLD_ID, ENTRY_ID)).thenReturn(true);

        assertTrue(coordinator.startHold(TRANSFER_ID));

        verify(holds).reserve(TRANSFER_ID);
        verify(sagaState).afterHold(TRANSFER_ID);
        verify(mutations).capture(TRANSFER_ID, HOLD_ID, DESTINATION_ID, true,
                approved.description(), CORRELATION_ID);
        verify(sagaState).markCaptured(TRANSFER_ID, HOLD_ID, ENTRY_ID);
        verify(mutations, never()).release(any(), any(), any(), any());
    }

    @Test
    void externalRestSagaDoesNotReleaseUntilS5AuthoritativelyConfirmsFailed() {
        Transfer clearing = transfer(TransferStatus.CLEARING, false);
        when(selections.findOrDefaultKafka(TRANSFER_ID)).thenReturn(S2Transport.REST);
        when(transfers.findById(TRANSFER_ID)).thenReturn(Optional.of(clearing));
        when(selections.findS5FinalDecision(TRANSFER_ID)).thenReturn(Optional.empty());

        assertFalse(coordinator.startHold(TRANSFER_ID));

        verify(sagaState, never()).beginExternalCompensation(any(), anyString());
        verify(mutations, never()).release(any(), any(), any(), anyString());
        verify(mutations, never()).capture(any(), any(), isNull(), anyBoolean(), any(), any());
    }

    @Test
    void externalSettledDecisionUsesRestCaptureAndNeverReleases() {
        Transfer clearing = transfer(TransferStatus.CLEARING, false);
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        CaptureResponse externalCapture = new CaptureResponse(
                new HoldResponse(HOLD_ID, SOURCE_ID, new Money(2_500_000L, "IRR"),
                        "CAPTURED", TRANSFER_ID, now.plusMinutes(15), ENTRY_ID, now, now),
                new JournalEntryResponse(ENTRY_ID, 1L, "TRANSFER_EXTERNAL", "TRANSFER", TRANSFER_ID,
                        "external transfer", new Money(2_500_000L, "IRR"), now, LocalDate.now(),
                        null, false, CORRELATION_ID.toString(), java.util.List.of()));
        when(selections.findOrDefaultKafka(TRANSFER_ID)).thenReturn(S2Transport.REST);
        when(transfers.findById(TRANSFER_ID)).thenReturn(Optional.of(clearing));
        when(selections.findS5FinalDecision(TRANSFER_ID)).thenReturn(Optional.of("SETTLED"));
        when(holdOperations.findByTransferId(TRANSFER_ID)).thenReturn(Optional.of(appliedHold));
        when(mutations.capture(TRANSFER_ID, HOLD_ID, null, false,
                clearing.description(), CORRELATION_ID)).thenReturn(externalCapture);
        when(sagaState.markCaptured(TRANSFER_ID, HOLD_ID, ENTRY_ID)).thenReturn(true);

        assertTrue(coordinator.startHold(TRANSFER_ID));

        verify(mutations).capture(TRANSFER_ID, HOLD_ID, null, false,
                clearing.description(), CORRELATION_ID);
        verify(sagaState).markCaptured(TRANSFER_ID, HOLD_ID, ENTRY_ID);
        verify(sagaState, never()).beginExternalCompensation(any(), anyString());
        verify(mutations, never()).release(any(), any(), any(), anyString());
    }

    @Test
    void externalFailedDecisionReleasesOnlyThePersistedHoldAndThenFailsTransfer() {
        Transfer clearing = transfer(TransferStatus.CLEARING, false);
        Transfer compensating = transfer(TransferStatus.COMPENSATING, false);
        when(selections.findOrDefaultKafka(TRANSFER_ID)).thenReturn(S2Transport.REST);
        when(transfers.findById(TRANSFER_ID)).thenReturn(Optional.of(clearing), Optional.of(compensating));
        when(selections.findS5FinalDecision(TRANSFER_ID)).thenReturn(Optional.of("FAILED"));
        when(sagaState.beginExternalCompensation(
                TRANSFER_ID, "S5 authoritative Inquiry status=FAILED")).thenReturn(true);
        when(holdOperations.findByTransferId(TRANSFER_ID)).thenReturn(Optional.of(appliedHold));
        when(mutations.release(TRANSFER_ID, HOLD_ID, CORRELATION_ID,
                "S5 authoritative Inquiry confirmed FAILED")).thenReturn(released);
        when(sagaState.markReleased(TRANSFER_ID, HOLD_ID)).thenReturn(true);

        assertTrue(coordinator.startHold(TRANSFER_ID));

        verify(sagaState).beginExternalCompensation(
                TRANSFER_ID, "S5 authoritative Inquiry status=FAILED");
        verify(mutations).release(TRANSFER_ID, HOLD_ID, CORRELATION_ID,
                "S5 authoritative Inquiry confirmed FAILED");
        verify(sagaState).markReleased(TRANSFER_ID, HOLD_ID);
        verify(mutations, never()).capture(any(), any(), isNull(), anyBoolean(), any(), any());
    }


    @Test
    void definitiveInsufficientFundsOnInternalHoldStopsBeforeCaptureOrRelease() {
        Transfer approved = transfer(TransferStatus.RISK_APPROVED, true);
        when(selections.findOrDefaultKafka(TRANSFER_ID)).thenReturn(S2Transport.REST);
        when(transfers.findById(TRANSFER_ID)).thenReturn(Optional.of(approved));
        doThrow(new S2RestHoldClient.S2HoldRejectedException(422, null))
                .when(holds).reserve(TRANSFER_ID);

        assertFalse(coordinator.startHold(TRANSFER_ID));

        verify(holds).reserve(TRANSFER_ID);
        verify(sagaState, never()).afterHold(TRANSFER_ID);
        verify(mutations, never()).capture(any(), any(), any(), anyBoolean(), any(), any());
        verify(mutations, never()).release(any(), any(), any(), anyString());
        verify(restOperations, never()).find(any(), anyString());
    }

    @Test
    void definitiveInsufficientFundsOnExternalHoldDoesNotEnqueueS5OrContinueSaga() {
        Transfer approved = transfer(TransferStatus.RISK_APPROVED, false);
        when(selections.findOrDefaultKafka(TRANSFER_ID)).thenReturn(S2Transport.REST);
        when(transfers.findById(TRANSFER_ID)).thenReturn(Optional.of(approved));
        doThrow(new S2RestHoldClient.S2HoldRejectedException(422, null))
                .when(holds).reserve(TRANSFER_ID);

        assertFalse(coordinator.startHold(TRANSFER_ID));

        verify(holds).reserve(TRANSFER_ID);
        // afterHold is the only path that moves an external REST transfer to CLEARING
        // and enqueues the S5 command through the shared outbox.
        verify(sagaState, never()).afterHold(TRANSFER_ID);
        verify(mutations, never()).capture(any(), any(), any(), anyBoolean(), any(), any());
        verify(mutations, never()).release(any(), any(), any(), anyString());
    }

    private static Transfer transfer(TransferStatus status, boolean internal) {
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        return new Transfer(
                TRANSFER_ID, "001200456789", internal ? "001200987654" : null,
                internal ? null : "IR430120000000000000000001",
                SOURCE_ID, internal ? DESTINATION_ID : null, 2_500_000L, "IRR",
                status, internal, "KAN-110 S2 REST Saga test",
                "kan110-" + TRANSFER_ID, CORRELATION_ID, "e".repeat(64),
                "APPROVED", 10, null, now, now, 0L,
                UUID.randomUUID(), UUID.randomUUID(), null, null, null);
    }
}
