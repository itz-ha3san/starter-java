package edu.softwarelab.starter.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import com.fasterxml.jackson.databind.ObjectMapper;
import edu.softwarelab.starter.domain.S2HoldOperationRepository;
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
    private S2HoldOperationRepository operations;
    private S2HoldReservationService service;
    private S2RestHoldClient.HoldCommand command;
    private S2RestHoldClient.HoldResponse response;
    private Transfer transfer;

    @BeforeEach
    void setUp() {
        client = mock(S2RestHoldClient.class);
        operations = mock(S2HoldOperationRepository.class);
        service = new S2HoldReservationService(client, operations,
                new ObjectMapper().findAndRegisterModules());
        command = new S2RestHoldClient.HoldCommand(
                TRANSFER_ID + ":hold",
                "{\"account_id\":\"" + SOURCE_ACCOUNT_ID + "\",\"amount\":{\"amount\":2500000,\"currency\":\"IRR\"},\"transfer_id\":\"" + TRANSFER_ID + "\",\"expires_in_seconds\":900}",
                2_500_000L);
        response = new S2RestHoldClient.HoldResponse(HOLD_ID, "ACTIVE",
                new S2RestHoldClient.Money(2_500_000L, "IRR"),
                OffsetDateTime.now(ZoneOffset.UTC).plusMinutes(15));
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        transfer = new Transfer(TRANSFER_ID, "001200456789", "001200987654", null,
                SOURCE_ACCOUNT_ID, UUID.randomUUID(), 2_500_000L, "IRR",
                TransferStatus.RISK_APPROVED, true, "KAN-31 test", "kan31-" + TRANSFER_ID,
                CORRELATION_ID, "hash", "APPROVED", 10, null, now, now, 0,
                UUID.randomUUID(), UUID.randomUUID(), null, null, null);
    }

    @Test
    void persistsExactRequestBeforeSendingAndStoresConfirmedHoldReference() throws Exception {
        HoldOperation pending = operation("PENDING", null, null);
        HoldOperation applied = operation("APPLIED", HOLD_ID, "{}");
        when(client.prepareHold(SOURCE_ACCOUNT_ID, 2_500_000L, "IRR", TRANSFER_ID))
                .thenReturn(command);
        when(operations.prepare(TRANSFER_ID, command.idempotencyKey(), command.requestBody()))
                .thenReturn(pending);
        when(client.createHold(command, CORRELATION_ID)).thenReturn(response);
        when(operations.markApplied(eq(TRANSFER_ID), eq(HOLD_ID), anyString())).thenReturn(applied);

        HoldOperation result = service.reserve(transfer);

        assertEquals("APPLIED", result.status());
        assertEquals(HOLD_ID, result.holdId());
        InOrder order = inOrder(operations, client);
        order.verify(operations).prepare(TRANSFER_ID, command.idempotencyKey(), command.requestBody());
        order.verify(client).createHold(command, CORRELATION_ID);
        order.verify(operations).markApplied(eq(TRANSFER_ID), eq(HOLD_ID), anyString());
    }

    @Test
    void returnsPreviouslyPersistedHoldWithoutSendingAnotherRequest() {
        HoldOperation applied = operation("APPLIED", HOLD_ID, "{}");
        when(client.prepareHold(SOURCE_ACCOUNT_ID, 2_500_000L, "IRR", TRANSFER_ID))
                .thenReturn(command);
        when(operations.prepare(TRANSFER_ID, command.idempotencyKey(), command.requestBody()))
                .thenReturn(applied);

        assertSame(applied, service.reserve(transfer));
        verify(client, never()).createHold(any(), any());
        verify(operations, never()).markApplied(any(), any(), any());
    }

    @Test
    void keepsAmbiguousOutcomeUnknownForRetryWithSamePersistedIdentity() {
        HoldOperation pending = operation("PENDING", null, null);
        HoldOperation unknown = operation("UNKNOWN", null, null);
        HoldOperation applied = operation("APPLIED", HOLD_ID, "{}");
        when(client.prepareHold(SOURCE_ACCOUNT_ID, 2_500_000L, "IRR", TRANSFER_ID))
                .thenReturn(command);
        when(operations.prepare(TRANSFER_ID, command.idempotencyKey(), command.requestBody()))
                .thenReturn(pending, unknown);
        when(client.createHold(command, CORRELATION_ID))
                .thenThrow(new S2RestHoldClient.S2HoldOutcomeUnknownException("timeout"))
                .thenReturn(response);
        when(operations.markUnknown(TRANSFER_ID, "OUTCOME_UNKNOWN")).thenReturn(unknown);
        when(operations.markApplied(eq(TRANSFER_ID), eq(HOLD_ID), anyString())).thenReturn(applied);

        assertThrows(S2RestHoldClient.S2HoldOutcomeUnknownException.class,
                () -> service.reserve(transfer));
        assertEquals("APPLIED", service.reserve(transfer).status());

        verify(operations, times(2)).prepare(
                TRANSFER_ID, command.idempotencyKey(), command.requestBody());
        verify(client, times(2)).createHold(command, CORRELATION_ID);
    }

    @Test
    void recordsOnlyConfirmedInsufficientFundsAsRejected() {
        HoldOperation pending = operation("PENDING", null, null);
        when(client.prepareHold(SOURCE_ACCOUNT_ID, 2_500_000L, "IRR", TRANSFER_ID))
                .thenReturn(command);
        when(operations.prepare(TRANSFER_ID, command.idempotencyKey(), command.requestBody()))
                .thenReturn(pending);
        when(client.createHold(command, CORRELATION_ID))
                .thenThrow(new S2RestHoldClient.S2HoldRejectedException(422, null));

        assertThrows(S2RestHoldClient.S2HoldRejectedException.class, () -> service.reserve(transfer));
        verify(operations).markRejected(TRANSFER_ID, "INSUFFICIENT_FUNDS");
        verify(operations, never()).markUnknown(any(), anyString());
    }

    @Test
    void refusesToCreateHoldBeforeSourceAccountHasBeenResolved() {
        Transfer unresolved = new Transfer(TRANSFER_ID, "001200456789", "001200987654", null,
                null, UUID.randomUUID(), 2_500_000L, "IRR",
                TransferStatus.RISK_APPROVED, true, "KAN-31 test", "kan31-" + TRANSFER_ID,
                CORRELATION_ID, "hash", "APPROVED", 10, null,
                transfer.createdAt(), transfer.updatedAt(), 0,
                UUID.randomUUID(), UUID.randomUUID(), null, null, null);

        assertThrows(IllegalArgumentException.class, () -> service.reserve(unresolved));
        verifyNoInteractions(client, operations);
    }

    private HoldOperation operation(String status, UUID holdId, String responseBody) {
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        return new HoldOperation(TRANSFER_ID, command.idempotencyKey(), command.requestBody(),
                status, holdId, responseBody, null, now, now);
    }
}
