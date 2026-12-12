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
import edu.softwarelab.starter.domain.SagaStepRepository;
import edu.softwarelab.starter.domain.OutboxRepository;
import edu.softwarelab.starter.domain.Transfer;
import edu.softwarelab.starter.domain.TransferEvent;
import edu.softwarelab.starter.domain.TransferRepository;
import edu.softwarelab.starter.domain.TransferStatus;
import edu.softwarelab.starter.messaging.MessageEnvelope;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class S5SettlementResultServiceTest {
    private static final UUID TRANSFER_ID = UUID.fromString("0192f5a0-7c1e-7d3a-9b2f-3c4d5e6f7a8b");
    private static final UUID EVENT_ID = UUID.fromString("0192f5a0-8a11-7b6c-8e4d-1a2b3c4d5e6f");
    private static final UUID SECOND_EVENT_ID = UUID.fromString("0192f5a0-8a11-7b6c-8e4d-1a2b3c4d5e6a");
    private static final UUID CORRELATION_ID = UUID.fromString("f18c2e22-80c8-4e1f-bc73-1ccfc21d1c9f");
    private static final String IBAN = "IR430120000000000000000001";
    private TransferRepository transfers;
    private OutboxRepository outbox;
    private SagaStepRepository sagaSteps;
    private SagaCommandService commands;
    private S5SettlementResultService service;

    @BeforeEach
    void setUp() {
        transfers = mock(TransferRepository.class);
        outbox = mock(OutboxRepository.class);
        sagaSteps = mock(SagaStepRepository.class);
        ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();

        when(sagaSteps.persistCommandPayload(
                any(UUID.class), anyString(), anyString()))
                .thenAnswer(invocation -> invocation.getArgument(2));

        commands = new SagaCommandService(outbox, sagaSteps, mapper);
        service = new S5SettlementResultService(transfers, commands, mapper);
    }

    @Test
    void acceptedResultPersistsReferenceAndMovesReservedTransferToClearingOnly() {
        Transfer transfer = transfer(TransferStatus.FUNDS_RESERVED);
        when(transfers.findByIdForUpdate(TRANSFER_ID)).thenReturn(Optional.of(transfer));
        when(transfers.registerProcessedEvent(eq("S5"), eq(EVENT_ID), eq(TRANSFER_ID), anyString()))
                .thenReturn(true);
        when(transfers.updateExternalReferenceAndStatus(
                eq(TRANSFER_ID), eq("S5-REF-001"), eq(TransferStatus.CLEARING), eq(4L))).thenReturn(true);

        var result = service.receive(EVENT_ID, envelope("APPLIED", "ACCEPTED", Map.of()));

        assertEquals(S5SettlementResultService.Outcome.APPLIED, result);
        verify(transfers).updateExternalReferenceAndStatus(
                TRANSFER_ID, "S5-REF-001", TransferStatus.CLEARING, 4L);
        verify(outbox, never()).enqueue(any(), any(), anyString(), anyString(), anyString());
        verify(transfers, never()).updateStatus(eq(TRANSFER_ID), eq(TransferStatus.SETTLED), anyLong());
    }

    @Test
    void settledResultQueuesCaptureButDoesNotMarkTransferSettledBeforeS2Confirms() {
        Transfer transfer = transfer(TransferStatus.CLEARING);
        when(transfers.findByIdForUpdate(TRANSFER_ID)).thenReturn(Optional.of(transfer));
        when(transfers.registerProcessedEvent(eq("S5"), eq(EVENT_ID), eq(TRANSFER_ID), anyString()))
                .thenReturn(true);
        when(transfers.registerS5FinalDecision(eq(TRANSFER_ID), eq("SETTLED"), eq(EVENT_ID), anyString()))
                .thenReturn(TransferRepository.S5FinalDecisionRegistration.RECORDED);
        when(transfers.updateExternalReferenceAndStatus(
                eq(TRANSFER_ID), eq("S5-REF-001"), eq(TransferStatus.CLEARING), eq(4L))).thenReturn(true);

        var result = service.receive(EVENT_ID, envelope("APPLIED", "SETTLED", Map.of()));

        assertEquals(S5SettlementResultService.Outcome.APPLIED, result);
        verify(outbox).enqueue(any(UUID.class), eq(TRANSFER_ID),
                eq(SagaCommandService.S2_CAPTURE_TOPIC), eq(TRANSFER_ID.toString()), anyString());
        verify(transfers, never()).updateStatus(eq(TRANSFER_ID), eq(TransferStatus.SETTLED), anyLong());

        verify(sagaSteps).ensureStep(TRANSFER_ID, "s2-capture");
        verify(sagaSteps).persistCommandPayload(eq(TRANSFER_ID), eq("s2-capture"), anyString());
    }

    @Test
    void definitiveS5SettlementResolvesEarlierUnknownAndPendingWithoutRelease() {
        Transfer transfer = transfer(TransferStatus.CLEARING);
        when(transfers.findByIdForUpdate(TRANSFER_ID))
                .thenReturn(Optional.of(transfer), Optional.of(transfer), Optional.of(transfer));
        when(transfers.registerProcessedEvent(eq("S5"), any(UUID.class), eq(TRANSFER_ID), anyString()))
                .thenReturn(true);
        when(transfers.registerS5FinalDecision(eq(TRANSFER_ID), eq("SETTLED"), eq(SECOND_EVENT_ID), anyString()))
                .thenReturn(TransferRepository.S5FinalDecisionRegistration.RECORDED);
        when(transfers.updateExternalReferenceAndStatus(
                eq(TRANSFER_ID), eq("S5-REF-001"), eq(TransferStatus.CLEARING), eq(4L))).thenReturn(true);

        UUID pendingEventId = UUID.randomUUID();
        MessageEnvelope unknown = nonFinalEnvelope(EVENT_ID, "UNKNOWN");
        MessageEnvelope pending = nonFinalEnvelope(pendingEventId, "PENDING");
        MessageEnvelope settled = envelope(SECOND_EVENT_ID, "APPLIED", "SETTLED", Map.of());

        assertEquals(S5SettlementResultService.Outcome.APPLIED, service.receive(EVENT_ID, unknown));
        assertEquals(S5SettlementResultService.Outcome.APPLIED, service.receive(pendingEventId, pending));
        verify(transfers, never()).registerS5FinalDecision(any(), anyString(), any(), anyString());
        verify(outbox, never()).enqueue(any(), any(), anyString(), anyString(), anyString());

        assertEquals(S5SettlementResultService.Outcome.APPLIED, service.receive(SECOND_EVENT_ID, settled));

        verify(transfers).registerS5FinalDecision(eq(TRANSFER_ID), eq("SETTLED"), eq(SECOND_EVENT_ID),
                anyString());
        verify(outbox, times(1)).enqueue(any(UUID.class), eq(TRANSFER_ID),
                eq(SagaCommandService.S2_CAPTURE_TOPIC), eq(TRANSFER_ID.toString()), anyString());
        verify(outbox, never()).enqueue(any(UUID.class), eq(TRANSFER_ID),
                eq(SagaCommandService.S2_RELEASE_TOPIC), eq(TRANSFER_ID.toString()), anyString());
    }

    @Test
    void duplicateDeliveryReturnsDuplicateAndDoesNotQueueSecondEffect() {
        when(transfers.findByIdForUpdate(TRANSFER_ID))
                .thenReturn(Optional.of(transfer(TransferStatus.FUNDS_RESERVED)));
        when(transfers.registerProcessedEvent(eq("S5"), eq(EVENT_ID), eq(TRANSFER_ID), anyString()))
                .thenReturn(false);

        assertEquals(S5SettlementResultService.Outcome.DUPLICATE,
                service.receive(EVENT_ID, envelope("APPLIED", "SETTLED", Map.of())));

        verify(transfers, never()).updateExternalReferenceAndStatus(any(), any(), any(), anyLong());
        verify(outbox, never()).enqueue(any(), any(), anyString(), anyString(), anyString());
    }

    @Test
    void lateRejectedEventCannotChangeSettledTransferOrReleaseFunds() {
        when(transfers.findByIdForUpdate(TRANSFER_ID))
                .thenReturn(Optional.of(transfer(TransferStatus.SETTLED)));
        when(transfers.registerProcessedEvent(eq("S5"), eq(EVENT_ID), eq(TRANSFER_ID), anyString()))
                .thenReturn(true);

        var rejected = MessageEnvelope.builder()
                .messageId(EVENT_ID).schemaVersion("3.0").transactionId(TRANSFER_ID)
                .correlationId(CORRELATION_ID).causationId(commands.messageId("s5-external-transfer", TRANSFER_ID))
                .occurredAt(OffsetDateTime.now(ZoneOffset.UTC)).producer("S5-STL")
                .messageType("ExecuteExternalTransferResult.v3")
                .operationId(commands.operationId("s5-external-transfer", TRANSFER_ID))
                .outcome("REJECTED").error(Map.of("code", "SETTLEMENT_REJECTED", "message", "late rejection"))
                .build();

        assertEquals(S5SettlementResultService.Outcome.IGNORED, service.receive(EVENT_ID, rejected));

        verify(transfers, never()).updateStatus(any(), any(), anyLong());
        verify(transfers, never()).updateExternalReferenceAndStatus(any(), any(), any(), anyLong());
        verify(outbox, never()).enqueue(any(), any(), anyString(), anyString(), anyString());
    }

    @Test
    void failedSettlementStartsCompensationAndWaitsForS2ReleaseConfirmation() {
        Transfer transfer = transfer(TransferStatus.FUNDS_RESERVED);
        when(transfers.findByIdForUpdate(TRANSFER_ID)).thenReturn(Optional.of(transfer));
        when(transfers.registerProcessedEvent(eq("S5"), eq(EVENT_ID), eq(TRANSFER_ID), anyString()))
                .thenReturn(true);
        when(transfers.registerS5FinalDecision(eq(TRANSFER_ID), eq("FAILED"), eq(EVENT_ID), anyString()))
                .thenReturn(TransferRepository.S5FinalDecisionRegistration.RECORDED);
        when(transfers.updateExternalReferenceAndStatus(
                TRANSFER_ID,
                "S5-REF-001",
                TransferStatus.COMPENSATING,
                4L)).thenReturn(true);

        assertEquals(S5SettlementResultService.Outcome.APPLIED,
                service.receive(EVENT_ID, envelope("APPLIED", "FAILED", Map.of())));

        verify(outbox).enqueue(any(UUID.class), eq(TRANSFER_ID),
                eq(SagaCommandService.S2_RELEASE_TOPIC), eq(TRANSFER_ID.toString()), anyString());
        verify(transfers).updateExternalReferenceAndStatus(
                TRANSFER_ID,
                "S5-REF-001",
                TransferStatus.COMPENSATING,
                4L);
        verify(transfers, never()).updateStatus(TRANSFER_ID, TransferStatus.FAILED, 4L);

        verify(sagaSteps).ensureStep(TRANSFER_ID, "s2-release");
        verify(sagaSteps).persistCommandPayload(eq(TRANSFER_ID), eq("s2-release"), anyString());
    }

    @Test
    void settledThenConflictingFailedWebhookQueuesCaptureOnlyOnce() {
        Transfer transfer = transfer(TransferStatus.CLEARING);
        when(transfers.findByIdForUpdate(TRANSFER_ID)).thenReturn(Optional.of(transfer));
        when(transfers.registerProcessedEvent(eq("S5"), any(UUID.class), eq(TRANSFER_ID), anyString()))
                .thenReturn(true);
        when(transfers.registerS5FinalDecision(eq(TRANSFER_ID), eq("SETTLED"), eq(EVENT_ID), anyString()))
                .thenReturn(TransferRepository.S5FinalDecisionRegistration.RECORDED);
        when(transfers.registerS5FinalDecision(eq(TRANSFER_ID), eq("FAILED"), eq(SECOND_EVENT_ID), anyString()))
                .thenReturn(TransferRepository.S5FinalDecisionRegistration.CONFLICTING_DECISION);
        when(transfers.updateExternalReferenceAndStatus(
                eq(TRANSFER_ID), eq("S5-REF-001"), eq(TransferStatus.CLEARING), eq(4L))).thenReturn(true);

        assertEquals(S5SettlementResultService.Outcome.APPLIED,
                service.receive(EVENT_ID, envelope(EVENT_ID, "APPLIED", "SETTLED", Map.of())));
        assertEquals(S5SettlementResultService.Outcome.IGNORED,
                service.receive(SECOND_EVENT_ID, envelope(SECOND_EVENT_ID, "APPLIED", "FAILED", Map.of())));

        verify(outbox, times(1)).enqueue(any(UUID.class), eq(TRANSFER_ID),
                eq(SagaCommandService.S2_CAPTURE_TOPIC), eq(TRANSFER_ID.toString()), anyString());
        verify(outbox, never()).enqueue(any(UUID.class), eq(TRANSFER_ID),
                eq(SagaCommandService.S2_RELEASE_TOPIC), eq(TRANSFER_ID.toString()), anyString());
    }

    @Test
    void failedThenOutOfOrderSettledWebhookQueuesReleaseOnlyOnce() {
        Transfer transfer = transfer(TransferStatus.CLEARING);
        when(transfers.findByIdForUpdate(TRANSFER_ID)).thenReturn(Optional.of(transfer));
        when(transfers.registerProcessedEvent(eq("S5"), any(UUID.class), eq(TRANSFER_ID), anyString()))
                .thenReturn(true);
        when(transfers.registerS5FinalDecision(eq(TRANSFER_ID), eq("FAILED"), eq(EVENT_ID), anyString()))
                .thenReturn(TransferRepository.S5FinalDecisionRegistration.RECORDED);
        when(transfers.registerS5FinalDecision(eq(TRANSFER_ID), eq("SETTLED"), eq(SECOND_EVENT_ID), anyString()))
                .thenReturn(TransferRepository.S5FinalDecisionRegistration.CONFLICTING_DECISION);
        when(transfers.updateExternalReferenceAndStatus(
                TRANSFER_ID,
                "S5-REF-001",
                TransferStatus.COMPENSATING,
                4L)).thenReturn(true);

        assertEquals(S5SettlementResultService.Outcome.APPLIED,
                service.receive(EVENT_ID, envelope(EVENT_ID, "APPLIED", "FAILED", Map.of())));
        assertEquals(S5SettlementResultService.Outcome.IGNORED,
                service.receive(SECOND_EVENT_ID, envelope(SECOND_EVENT_ID, "APPLIED", "SETTLED", Map.of())));

        verify(outbox, times(1)).enqueue(any(UUID.class), eq(TRANSFER_ID),
                eq(SagaCommandService.S2_RELEASE_TOPIC), eq(TRANSFER_ID.toString()), anyString());
        verify(outbox, never()).enqueue(any(UUID.class), eq(TRANSFER_ID),
                eq(SagaCommandService.S2_CAPTURE_TOPIC), eq(TRANSFER_ID.toString()), anyString());
    }

    @Test
    void eventIdMustEqualEnvelopeMessageId() {
        MessageEnvelope body = envelope("APPLIED", "SETTLED", Map.of());
        assertThrows(IllegalArgumentException.class,
                () -> service.receive(UUID.randomUUID(), body));
        verify(transfers, never()).findByIdForUpdate(any());
    }

    @Test
    void unknownSnapshotPersistsReferenceWithoutChangingTransferState() {
        Transfer transfer = transfer(TransferStatus.CLEARING);

        when(transfers.findByIdForUpdate(TRANSFER_ID)).thenReturn(Optional.of(transfer));
        when(transfers.registerProcessedEvent(
                eq("S5"), eq(EVENT_ID), eq(TRANSFER_ID), anyString()))
                .thenReturn(true);

        when(transfers.updateExternalReferenceAndStatus(
                TRANSFER_ID,
                "S5-REF-001",
                TransferStatus.CLEARING,
                4L)).thenReturn(true);

        assertEquals(S5SettlementResultService.Outcome.APPLIED,
                service.receive(EVENT_ID, envelope("APPLIED", "UNKNOWN", Map.of())));

        verify(transfers).updateExternalReferenceAndStatus(
                TRANSFER_ID,
                "S5-REF-001",
                TransferStatus.CLEARING,
                4L);

        verify(outbox, never()).enqueue(any(), any(), anyString(), anyString(), anyString());
        verify(transfers, never()).updateStatus(any(), any(), anyLong());
    }

    @Test
    void appliedSnapshotWithBlankExternalReferenceIsRejected() {
        Transfer transfer = transfer(TransferStatus.FUNDS_RESERVED);

        when(transfers.findByIdForUpdate(TRANSFER_ID)).thenReturn(Optional.of(transfer));

        when(transfers.registerProcessedEvent(eq("S5"), eq(EVENT_ID), eq(TRANSFER_ID), anyString()))
                .thenReturn(true);

        assertThrows(IllegalArgumentException.class, () -> service.receive(
                        EVENT_ID,
                        envelope("APPLIED", "SETTLED", Map.of("external_reference", " "))));

        verify(outbox, never()).enqueue(any(), any(), anyString(), anyString(), anyString());
        verify(transfers, never()).updateExternalReferenceAndStatus(any(), any(), any(), anyLong());
    }

    private MessageEnvelope nonFinalEnvelope(UUID eventId, String outcome) {
        var builder = MessageEnvelope.builder()
                .messageId(eventId).schemaVersion("3.0").transactionId(TRANSFER_ID)
                .correlationId(CORRELATION_ID).causationId(commands.messageId("s5-external-transfer", TRANSFER_ID))
                .occurredAt(OffsetDateTime.now(ZoneOffset.UTC)).producer("S5-STL")
                .messageType("ExecuteExternalTransferResult.v3")
                .operationId(commands.operationId("s5-external-transfer", TRANSFER_ID))
                .outcome(outcome);
        if ("UNKNOWN".equals(outcome)) {
            builder.error(Map.of("code", "SETTLEMENT_PENDING", "message", "S5 has no final result yet"));
        }
        return builder.build();
    }

    private MessageEnvelope envelope(String outcome, String status, Map<String, Object> extra) {
        return envelope(EVENT_ID, outcome, status, extra);
    }

    private MessageEnvelope envelope(UUID eventId, String outcome, String status,
                                     Map<String, Object> extra) {
        Map<String, Object> data = new java.util.LinkedHashMap<>();
        data.put("dest_iban", IBAN);
        data.put("amount", 2_500_000L);
        data.put("currency", "IRR");
        data.put("external_reference", "S5-REF-001");
        data.put("status", status);
        data.put("updated_at", "2026-12-05T13:00:00Z");
        data.putAll(extra);
        return MessageEnvelope.builder()
                .messageId(eventId).schemaVersion("3.0").transactionId(TRANSFER_ID)
                .correlationId(CORRELATION_ID).causationId(commands.messageId("s5-external-transfer", TRANSFER_ID))
                .occurredAt(OffsetDateTime.now(ZoneOffset.UTC)).producer("S5-STL")
                .messageType("ExecuteExternalTransferResult.v3")
                .operationId(commands.operationId("s5-external-transfer", TRANSFER_ID))
                .data(data).outcome(outcome).build();
    }

    private static Transfer transfer(TransferStatus status) {
        return new Transfer(TRANSFER_ID, "001200456789", null, IBAN,
                UUID.randomUUID(), null, 2_500_000L, "IRR", status,
                false, "external", "idem-s5-test", CORRELATION_ID, "a".repeat(64),
                "APPROVE", null, null, OffsetDateTime.parse("2026-12-05T12:00:00Z"),
                OffsetDateTime.parse("2026-12-05T12:00:01Z"), 4L);
    }
}
