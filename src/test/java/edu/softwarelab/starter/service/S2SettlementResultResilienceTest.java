package edu.softwarelab.starter.service;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import com.fasterxml.jackson.databind.ObjectMapper;
import edu.softwarelab.starter.domain.OutboxRepository;
import edu.softwarelab.starter.domain.SagaStepRepository;
import edu.softwarelab.starter.domain.SagaStepRepository.SagaStep;
import edu.softwarelab.starter.domain.Transfer;
import edu.softwarelab.starter.domain.TransferRepository;
import edu.softwarelab.starter.domain.TransferStatus;
import edu.softwarelab.starter.messaging.MessageEnvelope;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class S2SettlementResultResilienceTest {
    private static final UUID TRANSFER_ID = UUID.fromString("0192f5a0-7c1e-7d3a-9b2f-3c4d5e6f7a8b");
    private static final UUID MESSAGE_ID = UUID.fromString("0192f5a0-8a11-7b6c-8e4d-1a2b3c4d5e6f");
    private static final UUID CORRELATION_ID = UUID.fromString("f18c2e22-80c8-4e1f-bc73-1ccfc21d1c9f");
    private static final String STEP = "s2-hold";

    private TransferRepository transfers;
    private OutboxRepository outbox;
    private SagaStepRepository steps;
    private SagaCommandService commands;
    private S2SettlementResultService service;

    @BeforeEach
    void setUp() {
        transfers = mock(TransferRepository.class);
        outbox = mock(OutboxRepository.class);
        steps = mock(SagaStepRepository.class);
        ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
        commands = new SagaCommandService(outbox, steps, mapper);
        S2CommandPublisher publisher = new S2CommandPublisher(steps, outbox, mapper);
        service = new S2SettlementResultService(transfers, steps, commands, publisher, mapper);
    }

    @Test
    void ignoresResultForUnknownOperationBeforeTouchingTransferOrInbox() {
        MessageEnvelope result = validHoldResult();
        when(steps.findByOperationId(result.getOperationId())).thenReturn(Optional.empty());

        service.apply(result);

        verify(transfers, never()).findByIdForUpdate(any(UUID.class));
        verify(transfers, never()).registerS2ResultMessage(any(), any(), any(), anyString());
        verify(transfers, never()).updateStatus(any(), any(), anyLong());
        verifyNoInteractions(outbox);
    }

    @Test
    void ignoresResultWhenOperationBelongsToAnotherTransaction() {
        MessageEnvelope result = validHoldResult();
        when(steps.findByOperationId(result.getOperationId())).thenReturn(Optional.of(
                sagaStep(UUID.randomUUID(), STEP, result.getOperationId())));

        service.apply(result);

        verify(transfers, never()).findByIdForUpdate(any(UUID.class));
        verify(transfers, never()).registerS2ResultMessage(any(), any(), any(), anyString());
        verifyNoInteractions(outbox);
    }

    @Test
    void ignoresMessageIdReuseWithDifferentPayloadWithoutApplyingFinancialEffect() {
        MessageEnvelope result = validHoldResult();
        when(steps.findByOperationId(result.getOperationId())).thenReturn(Optional.of(
                sagaStep(TRANSFER_ID, STEP, result.getOperationId())));
        when(transfers.findByIdForUpdate(TRANSFER_ID)).thenReturn(Optional.of(holdingTransfer()));
        when(transfers.registerS2ResultMessage(eq(MESSAGE_ID), eq(result.getOperationId()),
                eq(TRANSFER_ID), anyString()))
                .thenReturn(TransferRepository.S2ResultInboxRegistration.CONFLICT);

        service.apply(result);

        verify(steps, never()).recordResult(any(), anyString(), anyString(), anyString());
        verify(transfers, never()).updateStatus(any(), any(), anyLong());
        verify(outbox, never()).enqueue(any(), any(), anyString(), anyString(), anyString());
    }

    @Test
    void ignoresUnknownResultTypeBeforeResolvingOperation() {
        MessageEnvelope result = validHoldResult();
        result.setMessageType("UnregisteredLedgerResult.v3");

        service.apply(result);

        verifyNoInteractions(steps, transfers, outbox);
    }

    @Test
    void ignoresResultWhenOperationStepDoesNotMatchResultType() {
        MessageEnvelope result = validHoldResult();
        when(steps.findByOperationId(result.getOperationId())).thenReturn(Optional.of(
                sagaStep(TRANSFER_ID, "s2-release", result.getOperationId())));

        service.apply(result);

        verify(transfers, never()).findByIdForUpdate(any(UUID.class));
        verify(transfers, never()).registerS2ResultMessage(any(), any(), any(), anyString());
        verifyNoInteractions(outbox);
    }

    @Test
    void ignoresResultWithMismatchedCorrelationBeforeInboxRegistration() {
        MessageEnvelope result = validHoldResult();
        when(steps.findByOperationId(result.getOperationId())).thenReturn(Optional.of(
                sagaStep(TRANSFER_ID, STEP, result.getOperationId())));
        when(transfers.findByIdForUpdate(TRANSFER_ID)).thenReturn(Optional.of(holdingTransfer()));
        result.setCorrelationId(UUID.randomUUID());

        service.apply(result);

        verify(transfers, never()).registerS2ResultMessage(any(), any(), any(), anyString());
        verify(transfers, never()).updateStatus(any(), any(), anyLong());
        verifyNoInteractions(outbox);
    }

    private MessageEnvelope validHoldResult() {
        UUID operationId = commands.operationId(STEP, TRANSFER_ID);
        return MessageEnvelope.builder()
                .messageId(MESSAGE_ID)
                .schemaVersion("3.0")
                .transactionId(TRANSFER_ID)
                .correlationId(CORRELATION_ID)
                .causationId(commands.messageId(STEP, TRANSFER_ID))
                .occurredAt(OffsetDateTime.now(ZoneOffset.UTC))
                .producer("S2-LDG")
                .messageType("HoldFundsResult.v3")
                .operationId(operationId)
                .data(Map.of("status", "HELD"))
                .outcome("APPLIED")
                .build();
    }

    private SagaStep sagaStep(UUID transferId, String step, UUID operationId) {
        String commandPayload = "{\"message_id\":\"" + commands.messageId(step, transferId)
                + "\",\"transaction_id\":\"" + transferId
                + "\",\"operation_id\":\"" + operationId
                + "\",\"message_type\":\"HoldFunds.v3\"}";
        return new SagaStep(UUID.randomUUID(), transferId, step, operationId,
                "PENDING", 0, commandPayload, null, null);
    }

    private static Transfer holdingTransfer() {
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        return new Transfer(TRANSFER_ID, "001200456789", "001200987654", null,
                UUID.randomUUID(), UUID.randomUUID(), 250_000L, "IRR", TransferStatus.HOLDING,
                true, "KAN-97 resilience test", "kan97-idempotency", CORRELATION_ID,
                "c".repeat(64), "APPROVED", 10, null, now, now, 0L);
    }
}
