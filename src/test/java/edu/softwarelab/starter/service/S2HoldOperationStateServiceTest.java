package edu.softwarelab.starter.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

import com.fasterxml.jackson.databind.ObjectMapper;
import edu.softwarelab.starter.domain.S2HoldOperationRepository;
import edu.softwarelab.starter.domain.S2HoldOperationRepository.HoldOperation;
import edu.softwarelab.starter.domain.Transfer;
import edu.softwarelab.starter.domain.TransferEvent;
import edu.softwarelab.starter.domain.TransferEventType;
import edu.softwarelab.starter.domain.TransferRepository;
import edu.softwarelab.starter.domain.TransferStatus;
import edu.softwarelab.starter.integration.s2.S2RestHoldClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class S2HoldOperationStateServiceTest {
    private static final UUID TRANSFER_ID = UUID.randomUUID();
    private static final UUID CORRELATION_ID = UUID.randomUUID();
    private static final UUID SOURCE_ID = UUID.randomUUID();
    private static final UUID DESTINATION_ID = UUID.randomUUID();
    private static final String IDEMPOTENCY_KEY = TRANSFER_ID + ":hold";
    private static final String REQUEST_BODY = "{\\"transfer_id\\":\\""
            + TRANSFER_ID + "\\"}";

    private TransferRepository transfers;
    private S2HoldOperationRepository operations;
    private S2HoldOperationStateService service;
    private Transfer holding;
    private HoldOperation rejected;
    private HoldOperation applied;

    @BeforeEach
    void setUp() {
        transfers = mock(TransferRepository.class);
        operations = mock(S2HoldOperationRepository.class);
        S2RestHoldClient client = mock(S2RestHoldClient.class);
        service = new S2HoldOperationStateService(
                transfers, operations, client, new ObjectMapper());

        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        holding = new Transfer(
                TRANSFER_ID, "001200456789", "001200987654", null,
                SOURCE_ID, DESTINATION_ID, 2_500_000L, "IRR",
                TransferStatus.HOLDING, true, "S2 Hold rejection test",
                "s2-hold-state-" + TRANSFER_ID, CORRELATION_ID, "c".repeat(64),
                "APPROVED", 10, null, now, now, 7L,
                UUID.randomUUID(), UUID.randomUUID(), null, null, null);
        rejected = operation("REJECTED", null, "INSUFFICIENT_FUNDS");
        applied = operation("APPLIED", UUID.randomUUID(), null);
    }

    @Test
    void definitiveInsufficientFundsPersistsRejectedOperationAndHoldFailedEvent() {
        when(transfers.findByIdForUpdate(TRANSFER_ID)).thenReturn(Optional.of(holding));
        when(operations.markRejected(TRANSFER_ID, "INSUFFICIENT_FUNDS")).thenReturn(rejected);
        when(transfers.updateStatus(TRANSFER_ID, TransferStatus.HOLD_FAILED, holding.version()))
                .thenReturn(true);

        HoldOperation result = service.rejected(TRANSFER_ID);

        assertSame(rejected, result);
        verify(operations).markRejected(TRANSFER_ID, "INSUFFICIENT_FUNDS");
        verify(transfers).updateStatus(TRANSFER_ID, TransferStatus.HOLD_FAILED, holding.version());

        ArgumentCaptor<TransferEvent> event = ArgumentCaptor.forClass(TransferEvent.class);
        verify(transfers).saveEvent(event.capture());
        assertEquals(TransferEventType.TRANSFER_FAILED, event.getValue().eventType());
        assertTrue(event.getValue().payload().contains("\\"reason_code\\":\\"INSUFFICIENT_FUNDS\\""));
        assertTrue(event.getValue().payload().contains("\\"next_status\\":\\"HOLD_FAILED\\""));
    }

    @Test
    void lateDefinitiveRejectionCannotOverwriteAlreadyAppliedHold() {
        Transfer reserved = new Transfer(
                TRANSFER_ID, holding.sourceAccountNumber(), holding.destAccountNumber(), holding.destIban(),
                holding.sourceAccountId(), holding.destAccountId(), holding.amount(), holding.currency(),
                TransferStatus.FUNDS_RESERVED, holding.isInternal(), holding.description(),
                holding.idempotencyKey(), holding.correlationId(), holding.requestHash(),
                holding.riskDecision(), holding.riskScore(), holding.externalReference(),
                holding.createdAt(), holding.updatedAt(), holding.version(), holding.ownerId(),
                holding.riskDecisionId(), holding.reviewReason(), holding.reviewDeadlineAt(), holding.failureReason());
        when(transfers.findByIdForUpdate(TRANSFER_ID)).thenReturn(Optional.of(reserved));
        when(operations.markRejected(TRANSFER_ID, "INSUFFICIENT_FUNDS")).thenReturn(applied);

        HoldOperation result = service.rejected(TRANSFER_ID);

        assertSame(applied, result);
        verify(operations).markRejected(TRANSFER_ID, "INSUFFICIENT_FUNDS");
        verify(transfers, never()).updateStatus(TRANSFER_ID, TransferStatus.HOLD_FAILED, reserved.version());
        verify(transfers, never()).saveEvent(org.mockito.ArgumentMatchers.any(TransferEvent.class));
    }

    private static HoldOperation operation(String status, UUID holdId, String lastError) {
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        return new HoldOperation(TRANSFER_ID, IDEMPOTENCY_KEY, REQUEST_BODY, status,
                holdId, holdId == null ? null : "{\\"hold_id\\":\\""+holdId+"\\"}",
                lastError, now, now);
    }
}
