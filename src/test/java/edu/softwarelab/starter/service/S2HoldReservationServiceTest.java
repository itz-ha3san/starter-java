package edu.softwarelab.starter.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

import com.fasterxml.jackson.databind.ObjectMapper;
import edu.softwarelab.starter.domain.S2HoldOperationRepository.HoldOperation;
import edu.softwarelab.starter.domain.Transfer;
import edu.softwarelab.starter.domain.TransferStatus;
import edu.softwarelab.starter.integration.s2.S2RestHoldClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

class S2HoldReservationServiceTest {
    private static final UUID TRANSFER_ID = UUID.randomUUID();
    private static final UUID SOURCE_ACCOUNT_ID = UUID.randomUUID();
    private static final UUID CORRELATION_ID = UUID.randomUUID();
    private static final UUID HOLD_ID = UUID.randomUUID();

    private S2RestHoldClient client;
    private S2HoldOperationStateService state;
    private S2HoldReservationService service;
    private S2RestHoldClient.HoldCommand command;
    private S2RestHoldClient.HoldResponse response;
    private S2HoldOperationStateService.PreparedHold prepared;
    private Transfer transfer;
    private HoldOperation pending;

    @BeforeEach
    void setUp() {
        client = mock(S2RestHoldClient.class);
        state = mock(S2HoldOperationStateService.class);
        service = new S2HoldReservationService(client, state,
                new ObjectMapper().findAndRegisterModules());
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        command = new S2RestHoldClient.HoldCommand(
                TRANSFER_ID + ":hold",
                "{\"account_id\":\"" + SOURCE_ACCOUNT_ID + "\",\"amount\":{\"amount\":2500000,\"currency\":\"IRR\"},\"transfer_id\":\"" + TRANSFER_ID + "\",\"expires_in_seconds\":900}",
                2_500_000L, SOURCE_ACCOUNT_ID, TRANSFER_ID);
        response = new S2RestHoldClient.HoldResponse(HOLD_ID, SOURCE_ACCOUNT_ID,
                new S2RestHoldClient.Money(2_500_000L, "IRR"), "ACTIVE", TRANSFER_ID,
                now.plusMinutes(15), null, now, null);
        transfer = new Transfer(TRANSFER_ID, "001200456789", "001200987654", null,
                SOURCE_ACCOUNT_ID, UUID.randomUUID(), 2_500_000L, "IRR",
                TransferStatus.HOLDING, true, "KAN-31 test", "kan31-" + TRANSFER_ID,
                CORRELATION_ID, "hash", "APPROVED", 10, null, now, now, 0,
                UUID.randomUUID(), UUID.randomUUID(), null, null, null);
        pending = operation("PENDING", null, null);
        prepared = new S2HoldOperationStateService.PreparedHold(transfer, command, pending, false);
    }

    @Test
    void sendsOnlyAfterStateServiceHasPersistedTheRequestAndStoresConfirmedReference()
            throws Exception {
        when(state.prepare(TRANSFER_ID)).thenReturn(Optional.of(prepared));
        when(client.createHold(command, CORRELATION_ID)).thenReturn(response);

        assertTrue(service.reserve(TRANSFER_ID));

        InOrder order = inOrder(state, client);
        order.verify(state).prepare(TRANSFER_ID);
        order.verify(client).createHold(command, CORRELATION_ID);
        order.verify(state).applied(eq(TRANSFER_ID), eq(HOLD_ID), anyString());
    }

    @Test
    void returnsWhenHoldWasAlreadyAppliedWithoutSendingAnotherRequest() {
        HoldOperation applied = operation("APPLIED", HOLD_ID, "{}");
        when(state.prepare(TRANSFER_ID)).thenReturn(Optional.of(
                new S2HoldOperationStateService.PreparedHold(transfer, null, applied, true)));

        assertTrue(service.reserve(TRANSFER_ID));
        verifyNoInteractions(client);
        verify(state, never()).applied(any(), any(), anyString());
    }

    @Test
    void recoversUnknownOutcomeByReusingThePersistedCommand() {
        HoldOperation unknown = operation("UNKNOWN", null, null);
        var retry = new S2HoldOperationStateService.PreparedHold(transfer, command, unknown, false);
        when(state.prepare(TRANSFER_ID)).thenReturn(Optional.of(prepared), Optional.of(retry));
        when(client.createHold(command, CORRELATION_ID))
                .thenThrow(new S2RestHoldClient.S2HoldOutcomeUnknownException("timeout"))
                .thenReturn(response);

        assertThrows(S2RestHoldClient.S2HoldOutcomeUnknownException.class,
                () -> service.reserve(TRANSFER_ID));
        assertTrue(service.reserve(TRANSFER_ID));

        verify(client, times(2)).createHold(command, CORRELATION_ID);
        verify(state).unknown(TRANSFER_ID, "OUTCOME_UNKNOWN");
        verify(state).applied(eq(TRANSFER_ID), eq(HOLD_ID), anyString());
    }

    @Test
    void acceptsAConcurrentDefinitiveSuccessAfterThisAttemptTimesOut() {
        HoldOperation applied = operation("APPLIED", HOLD_ID, "{}");
        when(state.prepare(TRANSFER_ID)).thenReturn(Optional.of(prepared));
        when(client.createHold(command, CORRELATION_ID))
                .thenThrow(new S2RestHoldClient.S2HoldOutcomeUnknownException("timeout"));
        when(state.unknown(TRANSFER_ID, "OUTCOME_UNKNOWN")).thenReturn(applied);

        assertTrue(service.reserve(TRANSFER_ID));
        verify(state).unknown(TRANSFER_ID, "OUTCOME_UNKNOWN");
        verify(state, never()).applied(any(), any(), anyString());
    }

    @Test
    void recordsOnlyConfirmedInsufficientFundsAsRejected() {
        when(state.prepare(TRANSFER_ID)).thenReturn(Optional.of(prepared));
        when(client.createHold(command, CORRELATION_ID))
                .thenThrow(new S2RestHoldClient.S2HoldRejectedException(422, null));

        assertThrows(S2RestHoldClient.S2HoldRejectedException.class,
                () -> service.reserve(TRANSFER_ID));
        verify(state).rejected(TRANSFER_ID);
        verify(state, never()).unknown(any(), anyString());
    }

    @Test
    void doesNotDispatchWhenTransferIsNotEligibleForRestHold() {
        when(state.prepare(TRANSFER_ID)).thenReturn(Optional.empty());

        assertFalse(service.reserve(TRANSFER_ID));
        verifyNoInteractions(client);
    }

    @Test
    void appliesPreviouslyPersistedDefinitiveResultWithoutAnotherRequest() {
        HoldOperation applied = operation("APPLIED", HOLD_ID, "{}");
        when(state.prepare(TRANSFER_ID)).thenReturn(Optional.of(
                new S2HoldOperationStateService.PreparedHold(transfer, command, applied, false)));

        assertTrue(service.reserve(TRANSFER_ID));
        verify(state).applied(TRANSFER_ID, HOLD_ID, "{}");
        verifyNoInteractions(client);
    }

    private HoldOperation operation(String status, UUID holdId, String responseBody) {
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        return new HoldOperation(TRANSFER_ID, command.idempotencyKey(), command.requestBody(),
                status, holdId, responseBody, null, now, now);
    }

    @Test
    void refusesStandaloneRestHoldActivationUntilFullSagaTransportIsImplemented() {
        assertThrows(IllegalStateException.class, () -> new S2HoldReservationService(
                client, state, new ObjectMapper(), mock(edu.softwarelab.starter.domain.S2HoldOperationRepository.class), true));
    }
}
