package edu.softwarelab.starter.service;

import static org.junit.jupiter.api.Assertions.*;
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
import edu.softwarelab.starter.domain.S2Transport;
import edu.softwarelab.starter.domain.S2TransportSelectionRepository;
import edu.softwarelab.starter.domain.Transfer;
import edu.softwarelab.starter.domain.TransferRepository;
import edu.softwarelab.starter.domain.TransferStatus;
import edu.softwarelab.starter.messaging.MessageEnvelope;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class S2SettlementResultServiceTest {
    private static final UUID TRANSFER_ID = UUID.fromString("0192f5a0-7c1e-7d3a-9b2f-3c4d5e6f7a8b");
    private static final UUID MESSAGE_ID = UUID.fromString("0192f5a0-8a11-7b6c-8e4d-1a2b3c4d5e6f");
    private static final UUID CORRELATION_ID = UUID.fromString("f18c2e22-80c8-4e1f-bc73-1ccfc21d1c9f");
    private static final String IBAN = "IR430120000000000000000001";
    private TransferRepository transfers;
    private OutboxRepository outbox;
    private SagaCommandService commands;
    private SagaStepRepository steps;
    private S2CommandPublisher s2Commands;
    private S2SettlementResultService service;

    @BeforeEach
    void setUp() {
        transfers = mock(TransferRepository.class);
        outbox = mock(OutboxRepository.class);
        steps = mock(SagaStepRepository.class);

        ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
        commands = new SagaCommandService(outbox, steps, mapper);

        when(steps.ensureStep(any(UUID.class), anyString())).thenAnswer(invocation -> {
            UUID transferId = invocation.getArgument(0);
            String step = invocation.getArgument(1);
            return new SagaStepRepository.SagaStep(UUID.randomUUID(), transferId, step,
                    commands.operationId(step, transferId), "PENDING", 0, null, null, null);
        });

        when(steps.persistCommandPayload(any(UUID.class), anyString(), anyString()))
                .thenAnswer(invocation -> invocation.getArgument(2));
        s2Commands = new S2CommandPublisher(steps, outbox, mapper);
        when(steps.recordResult(any(UUID.class), anyString(), anyString(), anyString()))
                .thenReturn(true);

        service = new S2SettlementResultService(transfers, steps, commands, s2Commands, mapper);
    }



    @Test
    void ignoresLateKafkaS2ResultsForRestPinnedTransfersBeforeLookingUpSagaSteps() {
        S2TransportSelectionRepository selections = mock(S2TransportSelectionRepository.class);
        when(selections.findOrDefaultKafka(TRANSFER_ID)).thenReturn(S2Transport.REST);
        S2SettlementResultService restPinned = new S2SettlementResultService(
                transfers, steps, commands, s2Commands, new ObjectMapper().findAndRegisterModules(), selections);

        restPinned.apply(envelope("HoldFundsResult.v3", "s2-hold", "APPLIED", "HELD"));

        verify(selections).findOrDefaultKafka(TRANSFER_ID);
        verify(steps, never()).findByOperationId(any(UUID.class));
        verify(transfers, never()).registerS2ResultMessage(any(), any(), any(), anyString());
        verify(outbox, never()).enqueue(any(), any(), anyString(), anyString(), anyString());
    }

    @Test
    void holdFundsAppliedQueuesS5OnlyAfterS2ConfirmsHeld() {
        when(transfers.findByIdForUpdate(TRANSFER_ID))
                .thenReturn(Optional.of(transfer(TransferStatus.HOLDING, false)),
                        Optional.of(transfer(TransferStatus.FUNDS_RESERVED, false, 5L)));
        when(transfers.registerS2ResultMessage(eq(MESSAGE_ID), any(UUID.class), eq(TRANSFER_ID), anyString()))
                .thenReturn(TransferRepository.S2ResultInboxRegistration.NEW);
        when(transfers.updateStatus(TRANSFER_ID, TransferStatus.FUNDS_RESERVED, 4L)).thenReturn(true);
        when(transfers.updateStatus(TRANSFER_ID, TransferStatus.CLEARING, 5L)).thenReturn(true);

        service.apply(envelope("HoldFundsResult.v3", "s2-hold", "APPLIED", "HELD"));

        verify(transfers).updateStatus(TRANSFER_ID, TransferStatus.FUNDS_RESERVED, 4L);
        verify(transfers).updateStatus(TRANSFER_ID, TransferStatus.CLEARING, 5L);
        verify(outbox).enqueue(any(UUID.class), eq(TRANSFER_ID),
                eq(edu.softwarelab.starter.messaging.S5ExternalTransferProducer.TOPIC), anyString(), anyString());
    }

    @Test
    void unknownHoldResultIsNotInterpretedAsFailedOrApproved() {
        when(transfers.findByIdForUpdate(TRANSFER_ID))
                .thenReturn(Optional.of(transfer(TransferStatus.HOLDING, false)));
        when(transfers.registerS2ResultMessage(eq(MESSAGE_ID), any(UUID.class), eq(TRANSFER_ID), anyString()))
                .thenReturn(TransferRepository.S2ResultInboxRegistration.NEW);

        service.apply(envelope("HoldFundsResult.v3", "s2-hold", "UNKNOWN", null));

        verify(transfers, never()).updateStatus(any(), any(), anyLong());
        verify(outbox, never()).enqueue(any(), any(), anyString(), anyString(), anyString());
    }

    @Test
    void definitiveHoldResultResolvesEarlierUnknownUsingTheSameOperation() {
        when(transfers.findByIdForUpdate(TRANSFER_ID))
                .thenReturn(Optional.of(transfer(TransferStatus.HOLDING, false)),
                        Optional.of(transfer(TransferStatus.HOLDING, false)),
                        Optional.of(transfer(TransferStatus.FUNDS_RESERVED, false, 5L)));
        when(transfers.registerS2ResultMessage(any(UUID.class), any(UUID.class), eq(TRANSFER_ID), anyString()))
                .thenReturn(TransferRepository.S2ResultInboxRegistration.NEW);
        when(transfers.updateStatus(TRANSFER_ID, TransferStatus.FUNDS_RESERVED, 4L)).thenReturn(true);
        when(transfers.updateStatus(TRANSFER_ID, TransferStatus.CLEARING, 5L)).thenReturn(true);

        MessageEnvelope unknown = envelope("HoldFundsResult.v3", "s2-hold", "UNKNOWN", null);
        MessageEnvelope applied = envelope("HoldFundsResult.v3", "s2-hold", "APPLIED", "HELD");
        applied.setMessageId(UUID.randomUUID());

        assertEquals(unknown.getOperationId(), applied.getOperationId());
        service.apply(unknown);
        verify(transfers, never()).updateStatus(any(), any(), anyLong());
        verify(outbox, never()).enqueue(any(), any(), anyString(), anyString(), anyString());

        service.apply(applied);

        verify(steps).recordResult(eq(TRANSFER_ID), eq("s2-hold"), eq("UNKNOWN"), anyString());
        verify(steps).recordResult(eq(TRANSFER_ID), eq("s2-hold"), eq("APPLIED"), anyString());
        verify(transfers).updateStatus(TRANSFER_ID, TransferStatus.FUNDS_RESERVED, 4L);
        verify(transfers).updateStatus(TRANSFER_ID, TransferStatus.CLEARING, 5L);
        verify(outbox).enqueue(any(UUID.class), eq(TRANSFER_ID),
                eq(edu.softwarelab.starter.messaging.S5ExternalTransferProducer.TOPIC),
                anyString(), anyString());
    }

    @Test
    void duplicateS2MessageIsAcknowledgedByNoOpWithoutAnotherEffect() {
        when(transfers.findByIdForUpdate(TRANSFER_ID))
                .thenReturn(Optional.of(transfer(TransferStatus.HOLDING, false)));
        when(transfers.registerS2ResultMessage(eq(MESSAGE_ID), any(UUID.class), eq(TRANSFER_ID), anyString()))
                .thenReturn(TransferRepository.S2ResultInboxRegistration.DUPLICATE);

        service.apply(envelope("HoldFundsResult.v3", "s2-hold", "APPLIED", "HELD"));

        verify(transfers, never()).updateStatus(any(), any(), anyLong());
        verify(outbox, never()).enqueue(any(), any(), anyString(), anyString(), anyString());
    }

    @Test
    void successfulInternalLedgerOperationSettlesOnlyAfterS2TypedResult() {
        when(transfers.findByIdForUpdate(TRANSFER_ID))
                .thenReturn(Optional.of(transfer(TransferStatus.EXECUTING, true)));
        when(transfers.registerS2ResultMessage(eq(MESSAGE_ID), any(UUID.class), eq(TRANSFER_ID), anyString()))
                .thenReturn(TransferRepository.S2ResultInboxRegistration.NEW);
        when(transfers.updateStatus(TRANSFER_ID, TransferStatus.SETTLED, 4L)).thenReturn(true);

        service.apply(envelope("ExecuteInternalTransferResult.v3",
                "s2-internal-transfer", "APPLIED", "INTERNAL_TRANSFERRED"));

        verify(transfers).updateStatus(TRANSFER_ID, TransferStatus.SETTLED, 4L);
        verify(outbox, never()).enqueue(any(), any(), anyString(), anyString(), anyString());
    }

    @Test
    void rejectedInternalOperationQueuesReleaseAndRemainsCompensating() {
        when(transfers.findByIdForUpdate(TRANSFER_ID))
                .thenReturn(Optional.of(transfer(TransferStatus.FUNDS_RESERVED, true)));
        when(transfers.registerS2ResultMessage(eq(MESSAGE_ID), any(UUID.class), eq(TRANSFER_ID), anyString()))
                .thenReturn(TransferRepository.S2ResultInboxRegistration.NEW);
        when(transfers.updateStatus(TRANSFER_ID, TransferStatus.COMPENSATING, 4L)).thenReturn(true);

        service.apply(envelope("ExecuteInternalTransferResult.v3",
                "s2-internal-transfer", "REJECTED", null));

        verify(transfers).updateStatus(TRANSFER_ID, TransferStatus.COMPENSATING, 4L);
        verify(outbox).enqueue(any(UUID.class), eq(TRANSFER_ID),
                eq(S2CommandPublisher.RELEASE_TOPIC), eq(TRANSFER_ID.toString()), anyString());
        verify(transfers, never()).updateStatus(TRANSFER_ID, TransferStatus.FAILED, 4L);
    }

    @Test
    void appliedInternalHoldQueuesExecutionAndMovesToExecuting() {
        when(transfers.findByIdForUpdate(TRANSFER_ID))
                .thenReturn(Optional.of(transfer(TransferStatus.HOLDING, true)),
                        Optional.of(transfer(TransferStatus.FUNDS_RESERVED, true, 5L)));
        when(transfers.registerS2ResultMessage(eq(MESSAGE_ID), any(UUID.class), eq(TRANSFER_ID), anyString()))
                .thenReturn(TransferRepository.S2ResultInboxRegistration.NEW);
        when(transfers.updateStatus(TRANSFER_ID, TransferStatus.FUNDS_RESERVED, 4L)).thenReturn(true);
        when(transfers.updateStatus(TRANSFER_ID, TransferStatus.EXECUTING, 5L)).thenReturn(true);

        service.apply(envelope("HoldFundsResult.v3", "s2-hold", "APPLIED", "HELD"));

        verify(transfers).updateStatus(TRANSFER_ID, TransferStatus.FUNDS_RESERVED, 4L);
        verify(transfers).updateStatus(TRANSFER_ID, TransferStatus.EXECUTING, 5L);
        verify(outbox).enqueue(any(UUID.class), eq(TRANSFER_ID),
                eq(S2CommandPublisher.INTERNAL_TRANSFER_TOPIC), eq(TRANSFER_ID.toString()), anyString());
    }

    @Test
    void rejectedHoldMovesTransferToHoldFailed() {
        when(transfers.findByIdForUpdate(TRANSFER_ID))
                .thenReturn(Optional.of(transfer(TransferStatus.HOLDING, false)));
        when(transfers.registerS2ResultMessage(eq(MESSAGE_ID), any(UUID.class), eq(TRANSFER_ID), anyString()))
                .thenReturn(TransferRepository.S2ResultInboxRegistration.NEW);
        when(transfers.updateStatus(TRANSFER_ID, TransferStatus.HOLD_FAILED, 4L)).thenReturn(true);

        service.apply(envelope("HoldFundsResult.v3", "s2-hold", "REJECTED", null));

        verify(transfers).updateStatus(TRANSFER_ID, TransferStatus.HOLD_FAILED, 4L);
        verify(transfers, never()).updateStatus(TRANSFER_ID, TransferStatus.FAILED, 4L);
    }

    @Test
    void pendingResultIsRecordedWithoutTreatingItAsSuccess() {
        when(transfers.findByIdForUpdate(TRANSFER_ID))
                .thenReturn(Optional.of(transfer(TransferStatus.HOLDING, false)));
        when(transfers.registerS2ResultMessage(eq(MESSAGE_ID), any(UUID.class), eq(TRANSFER_ID), anyString()))
                .thenReturn(TransferRepository.S2ResultInboxRegistration.NEW);

        service.apply(envelope("HoldFundsResult.v3", "s2-hold", "PENDING", null));

        verify(steps).recordResult(eq(TRANSFER_ID), eq("s2-hold"), eq("PENDING"), anyString());
        verify(transfers, never()).updateStatus(any(), any(), anyLong());
        verify(outbox, never()).enqueue(any(), any(), anyString(), anyString(), anyString());
    }

    @Test
    void terminalSagaStepCannotBeOverwrittenByLateResult() {
        when(transfers.findByIdForUpdate(TRANSFER_ID))
                .thenReturn(Optional.of(transfer(TransferStatus.SETTLED, true)));
        when(transfers.registerS2ResultMessage(eq(MESSAGE_ID), any(UUID.class), eq(TRANSFER_ID), anyString()))
                .thenReturn(TransferRepository.S2ResultInboxRegistration.NEW);
        when(steps.recordResult(eq(TRANSFER_ID), eq("s2-internal-transfer"), eq("APPLIED"), anyString()))
                .thenReturn(false);

        service.apply(envelope("ExecuteInternalTransferResult.v3",
                "s2-internal-transfer", "APPLIED", "INTERNAL_TRANSFERRED"));

        verify(transfers, never()).updateStatus(any(), any(), anyLong());
        verify(outbox, never()).enqueue(any(), any(), anyString(), anyString(), anyString());
    }

    @Test
    void mismatchedTransactionIdIsIgnoredBeforeInboxRegistration() {
        MessageEnvelope valid = envelope("HoldFundsResult.v3", "s2-hold", "APPLIED", "HELD");
        valid.setTransactionId(UUID.randomUUID());

        service.apply(valid);

        verify(transfers, never()).registerS2ResultMessage(any(), any(), any(), anyString());
        verify(transfers, never()).updateStatus(any(), any(), anyLong());
    }

    @Test
    void appliedReleaseFinalizesCompensationOnlyAfterS2ConfirmsReleased() {
        when(transfers.findByIdForUpdate(TRANSFER_ID))
                .thenReturn(Optional.of(transfer(TransferStatus.COMPENSATING, false)));
        when(transfers.registerS2ResultMessage(eq(MESSAGE_ID), any(UUID.class), eq(TRANSFER_ID), anyString()))
                .thenReturn(TransferRepository.S2ResultInboxRegistration.NEW);
        when(transfers.updateStatus(TRANSFER_ID, TransferStatus.FAILED, 4L)).thenReturn(true);

        service.apply(envelope("ReleaseFundsResult.v3", "s2-release", "APPLIED", "RELEASED"));

        verify(transfers).updateStatus(TRANSFER_ID, TransferStatus.FAILED, 4L);
        verify(outbox, never()).enqueue(any(), any(), anyString(), anyString(), anyString());
    }

    @Test
    void rejectedReleaseKeepsTransferInCompensationForRecovery() {
        when(transfers.findByIdForUpdate(TRANSFER_ID))
                .thenReturn(Optional.of(transfer(TransferStatus.COMPENSATING, false)));
        when(transfers.registerS2ResultMessage(eq(MESSAGE_ID), any(UUID.class), eq(TRANSFER_ID), anyString()))
                .thenReturn(TransferRepository.S2ResultInboxRegistration.NEW);

        service.apply(envelope("ReleaseFundsResult.v3", "s2-release", "REJECTED", null));

        verify(transfers, never()).updateStatus(any(), any(), anyLong());
        verify(outbox, never()).enqueue(any(), any(), anyString(), anyString(), anyString());
    }

    @Test
    void unknownReleaseDoesNotBecomeAConfirmedFailureOrTriggerAnotherMoneyMutation() {
        when(transfers.findByIdForUpdate(TRANSFER_ID))
                .thenReturn(Optional.of(transfer(TransferStatus.COMPENSATING, false)));
        when(transfers.registerS2ResultMessage(eq(MESSAGE_ID), any(UUID.class), eq(TRANSFER_ID), anyString()))
                .thenReturn(TransferRepository.S2ResultInboxRegistration.NEW);

        service.apply(envelope("ReleaseFundsResult.v3", "s2-release", "UNKNOWN", null));

        verify(steps).recordResult(eq(TRANSFER_ID), eq("s2-release"), eq("UNKNOWN"), anyString());
        verify(transfers, never()).updateStatus(any(), any(), anyLong());
        verify(outbox, never()).enqueue(any(), any(), anyString(), anyString(), anyString());
    }

    @Test
    void definitiveReleaseResultResolvesEarlierUnknownWithoutAnotherMoneyMutation() {
        when(transfers.findByIdForUpdate(TRANSFER_ID))
                .thenReturn(Optional.of(transfer(TransferStatus.COMPENSATING, false)),
                        Optional.of(transfer(TransferStatus.COMPENSATING, false)));
        when(transfers.registerS2ResultMessage(any(UUID.class), any(UUID.class), eq(TRANSFER_ID), anyString()))
                .thenReturn(TransferRepository.S2ResultInboxRegistration.NEW);
        when(transfers.updateStatus(TRANSFER_ID, TransferStatus.FAILED, 4L)).thenReturn(true);

        MessageEnvelope unknown = envelope("ReleaseFundsResult.v3", "s2-release", "UNKNOWN", null);
        MessageEnvelope applied = envelope("ReleaseFundsResult.v3", "s2-release", "APPLIED", "RELEASED");
        applied.setMessageId(UUID.randomUUID());

        assertEquals(unknown.getOperationId(), applied.getOperationId());
        service.apply(unknown);
        verify(transfers, never()).updateStatus(any(), any(), anyLong());
        verify(outbox, never()).enqueue(any(), any(), anyString(), anyString(), anyString());

        service.apply(applied);

        verify(steps).recordResult(eq(TRANSFER_ID), eq("s2-release"), eq("UNKNOWN"), anyString());
        verify(steps).recordResult(eq(TRANSFER_ID), eq("s2-release"), eq("APPLIED"), anyString());
        verify(transfers).updateStatus(TRANSFER_ID, TransferStatus.FAILED, 4L);
        verify(outbox, never()).enqueue(any(), any(), anyString(), anyString(), anyString());
    }

    @Test
    void rejectedCaptureNeverFallsBackToReleaseOfPotentiallyConsumedHold() {
        when(transfers.findByIdForUpdate(TRANSFER_ID))
                .thenReturn(Optional.of(transfer(TransferStatus.CLEARING, false)));
        when(transfers.registerS2ResultMessage(eq(MESSAGE_ID), any(UUID.class), eq(TRANSFER_ID), anyString()))
                .thenReturn(TransferRepository.S2ResultInboxRegistration.NEW);

        service.apply(envelope("CaptureFundsResult.v3", "s2-capture", "REJECTED", null));

        verify(transfers, never()).updateStatus(any(), any(), anyLong());
        verify(outbox, never()).enqueue(any(), any(), anyString(), anyString(), anyString());
    }

    @Test
    void releaseCommandRetryReusesTheSameMessageOperationAndCanonicalPayload() {
        Transfer compensating = transfer(TransferStatus.COMPENSATING, true);
        java.util.concurrent.atomic.AtomicReference<String> canonicalPayload =
                new java.util.concurrent.atomic.AtomicReference<>();
        when(steps.persistCommandPayload(eq(TRANSFER_ID), eq("s2-release"), anyString()))
                .thenAnswer(invocation -> {
                    canonicalPayload.compareAndSet(null, invocation.getArgument(2));
                    return canonicalPayload.get();
                });

        UUID firstMessageId = s2Commands.publishReleaseFunds(compensating);
        UUID retryMessageId = s2Commands.publishReleaseFunds(compensating);

        assertEquals(firstMessageId, retryMessageId);
        verify(steps, times(2)).ensureStep(TRANSFER_ID, "s2-release");

        org.mockito.ArgumentCaptor<String> payloads =
                org.mockito.ArgumentCaptor.forClass(String.class);
        verify(outbox, times(2)).enqueue(
                eq(firstMessageId), eq(TRANSFER_ID), eq(S2CommandPublisher.RELEASE_TOPIC),
                eq(TRANSFER_ID.toString()), payloads.capture());

        assertEquals(payloads.getAllValues().get(0), payloads.getAllValues().get(1));
        try {
            var command = new ObjectMapper().readTree(payloads.getAllValues().get(0));
            assertEquals(firstMessageId.toString(), command.path("message_id").asText());
            assertEquals(TRANSFER_ID.toString(), command.path("transaction_id").asText());
            assertEquals(commands.operationId("s2-release", TRANSFER_ID).toString(),
                    command.path("operation_id").asText());
            assertEquals("ReleaseFunds.v3", command.path("message_type").asText());
        } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
            fail("Release command must be valid JSON", ex);
        }
    }

    @Test
    void appliedS2ResultRejectsAdditionalFieldsBeforeInboxOrSagaMutation() {
        when(transfers.findByIdForUpdate(TRANSFER_ID))
                .thenReturn(Optional.of(transfer(TransferStatus.HOLDING, false)));

        MessageEnvelope malformed = envelope("HoldFundsResult.v3", "s2-hold", "APPLIED", "HELD");
        malformed.setData(Map.of("status", "HELD", "unexpected", "must-not-be-ignored"));

        assertThrows(IllegalArgumentException.class, () -> service.apply(malformed));

        verify(transfers, never()).registerS2ResultMessage(any(), any(), any(), anyString());
        verify(steps, never()).recordResult(any(), anyString(), anyString(), anyString());
        verify(transfers, never()).updateStatus(any(), any(), anyLong());
        verify(outbox, never()).enqueue(any(), any(), anyString(), anyString(), anyString());
    }

    private MessageEnvelope envelope(String messageType, String step, String outcome, String ledgerStatus) {
        Object data = ledgerStatus == null ? null : Map.of("status", ledgerStatus);
        String commandType = switch (messageType) {
            case "HoldFundsResult.v3" -> "HoldFunds.v3";
            case "ExecuteInternalTransferResult.v3" -> "ExecuteInternalTransfer.v3";
            case "CaptureFundsResult.v3" -> "CaptureFunds.v3";
            case "ReleaseFundsResult.v3" -> "ReleaseFunds.v3";
            default -> throw new IllegalArgumentException("unsupported test result " + messageType);
        };
        UUID operationId = commands.operationId(step, TRANSFER_ID);
        String commandPayload = "{\"message_id\":\"" + commands.messageId(step, TRANSFER_ID)
                + "\",\"transaction_id\":\"" + TRANSFER_ID
                + "\",\"operation_id\":\"" + operationId
                + "\",\"message_type\":\"" + commandType + "\"}";
        when(steps.findByOperationId(operationId)).thenReturn(Optional.of(
                new SagaStepRepository.SagaStep(UUID.randomUUID(), TRANSFER_ID, step, operationId,
                        "PENDING", 0, commandPayload, null, null)));
        return MessageEnvelope.builder()
                .messageId(MESSAGE_ID).schemaVersion("3.0").transactionId(TRANSFER_ID)
                .correlationId(CORRELATION_ID).causationId(UUID.randomUUID())
                .occurredAt(OffsetDateTime.now(ZoneOffset.UTC)).producer("S2-LDG")
                .messageType(messageType).operationId(operationId)
                .causationId(commands.messageId(step, TRANSFER_ID))
                .data(data).outcome(outcome)
                .error(("REJECTED".equals(outcome) || "UNKNOWN".equals(outcome))
                        ? operationError("LEDGER_UNCERTAIN", CORRELATION_ID) : null)
                .build();
    }

    private static Map<String, Object> operationError(String code, UUID correlationId) {
        return Map.of(
                "code", code,
                "retryable", true,
                "public_message", "Ledger operation remains unresolved",
                "problem", Map.of(
                        "type", "https://errors.labbank.example/ledger-uncertain",
                        "title", "Ledger operation unresolved",
                        "status", 503,
                        "code", code,
                        "detail", "The ledger has not confirmed a definitive operation result",
                        "correlation_id", correlationId.toString()));
    }

    @Test
    void malformedRejectedErrorIsStoredAsUnknownAndCannotTriggerCompensation() {
        when(transfers.findByIdForUpdate(TRANSFER_ID))
                .thenReturn(Optional.of(transfer(TransferStatus.FUNDS_RESERVED, true)));
        when(transfers.registerS2ResultMessage(eq(MESSAGE_ID), any(UUID.class), eq(TRANSFER_ID), anyString()))
                .thenReturn(TransferRepository.S2ResultInboxRegistration.NEW);

        MessageEnvelope rejected = envelope(
                "ExecuteInternalTransferResult.v3", "s2-internal-transfer", "REJECTED", null);
        rejected.setError(Map.of(
                "code", "ACCOUNT_BLOCKED",
                "retryable", false,
                "public_message", "The account is blocked",
                "problem", Map.of(
                        "type", "https://errors.labbank.example/account-blocked",
                        "title", "Account blocked",
                        "status", 422,
                        "code", "DIFFERENT_PROBLEM_CODE",
                        "detail", "The account cannot accept the transfer",
                        "correlation_id", CORRELATION_ID.toString())));

        service.apply(rejected);

        verify(steps).recordResult(eq(TRANSFER_ID), eq("s2-internal-transfer"), eq("UNKNOWN"), anyString());
        verify(steps, never()).recordResult(eq(TRANSFER_ID), eq("s2-internal-transfer"), eq("REJECTED"), anyString());
        verify(transfers, never()).updateStatus(any(), any(), anyLong());
        verify(outbox, never()).enqueue(any(), any(), anyString(), anyString(), anyString());
        verify(transfers).saveEvent(argThat(event ->
                event.eventType() == edu.softwarelab.starter.domain.TransferEventType.S2_RESULT_UNKNOWN));
    }

    @Test
    void rejectedErrorWithWrongProblemCorrelationIsNotTrusted() {
        when(transfers.findByIdForUpdate(TRANSFER_ID))
                .thenReturn(Optional.of(transfer(TransferStatus.HOLDING, false)));
        when(transfers.registerS2ResultMessage(any(UUID.class), any(UUID.class), eq(TRANSFER_ID), anyString()))
                .thenReturn(TransferRepository.S2ResultInboxRegistration.NEW);

        MessageEnvelope rejected = envelope("HoldFundsResult.v3", "s2-hold", "REJECTED", null);
        rejected.setMessageId(UUID.randomUUID());
        rejected.setError(operationError("ACCOUNT_BLOCKED", UUID.randomUUID()));

        service.apply(rejected);

        verify(steps).recordResult(eq(TRANSFER_ID), eq("s2-hold"), eq("UNKNOWN"), anyString());
        verify(transfers, never()).updateStatus(any(), any(), anyLong());
        verify(outbox, never()).enqueue(any(), any(), anyString(), anyString(), anyString());
    }

    private static Transfer transfer(TransferStatus status, boolean internal) {
        return transfer(status, internal, 4L);
    }

    private static Transfer transfer(TransferStatus status, boolean internal, long version) {
        return new Transfer(TRANSFER_ID,
                "001200456789", internal ? "001200987654" : null, internal ? null : IBAN,
                UUID.randomUUID(), internal ? UUID.randomUUID() : null,
                2_500_000L, "IRR", status, internal, "test",
                "idem-s2-test", CORRELATION_ID, "b".repeat(64),
                "APPROVE", null, null, OffsetDateTime.parse("2026-12-05T12:00:00Z"),
                OffsetDateTime.parse("2026-12-05T12:00:01Z"), version);
    }
}
