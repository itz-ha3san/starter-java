package edu.softwarelab.starter.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.UUID;
import java.util.HashMap;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import edu.softwarelab.starter.domain.OutboxRepository;
import edu.softwarelab.starter.domain.SagaStepRepository;
import edu.softwarelab.starter.domain.Transfer;
import edu.softwarelab.starter.domain.TransferStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class SagaCommandServiceTest {

    private static final UUID TRANSFER_ID =
            UUID.fromString("0192f5a0-7c1e-7d3a-9b2f-3c4d5e6f7a8b");
    private static final UUID CORRELATION_ID =
            UUID.fromString("f18c2e22-80c8-4e1f-bc73-1ccfc21d1c9f");
    private static final String IBAN = "IR430120000000000000000001";

    private OutboxRepository outbox;
    private SagaStepRepository steps;
    private ObjectMapper mapper;
    private SagaCommandService commands;

    @BeforeEach
    void setUp() {
        outbox = org.mockito.Mockito.mock(OutboxRepository.class);
        steps = org.mockito.Mockito.mock(SagaStepRepository.class);
        mapper = new ObjectMapper().findAndRegisterModules();

        Map<String, String> canonicalPayloads = new HashMap<>();
        when(steps.persistCommandPayload(
                eq(TRANSFER_ID), anyString(), anyString()))
                .thenAnswer(invocation -> {
                    String step = invocation.getArgument(1);
                    String proposedPayload = invocation.getArgument(2);
                    return canonicalPayloads.computeIfAbsent(
                            step, ignored -> proposedPayload);
                });

        commands = new SagaCommandService(outbox, steps, mapper);
    }

    @Test
    void captureCommandPersistsSagaStepAndCanonicalPayloadBeforeOutbox() throws Exception {
        Transfer transfer = externalTransfer();
        UUID messageId = commands.enqueueCaptureFunds(transfer);

        ArgumentCaptor<String> payloadCaptor = ArgumentCaptor.forClass(String.class);
        verify(steps).ensureStep(TRANSFER_ID, "s2-capture");
        verify(steps).persistCommandPayload(
                eq(TRANSFER_ID), eq("s2-capture"), payloadCaptor.capture());

        String payload = payloadCaptor.getValue();
        assertNotNull(payload);
        JsonNode envelope = mapper.readTree(payload);
        assertEquals(messageId.toString(), envelope.path("message_id").asText());
        assertEquals(TRANSFER_ID.toString(), envelope.path("transaction_id").asText());
        assertEquals(commands.operationId("s2-capture", TRANSFER_ID).toString(),
                envelope.path("operation_id").asText());
        assertEquals("CaptureFunds.v3", envelope.path("message_type").asText());

        verify(outbox).enqueue(messageId, TRANSFER_ID,
                SagaCommandService.S2_CAPTURE_TOPIC, TRANSFER_ID.toString(), payload);
    }

    @Test
    void releaseCommandPersistsSagaStepAndCanonicalPayloadBeforeOutbox() throws Exception {
        Transfer transfer = externalTransfer();
        UUID messageId = commands.enqueueReleaseFunds(transfer);

        ArgumentCaptor<String> payloadCaptor = ArgumentCaptor.forClass(String.class);
        verify(steps).ensureStep(TRANSFER_ID, "s2-release");
        verify(steps).persistCommandPayload(
                eq(TRANSFER_ID), eq("s2-release"), payloadCaptor.capture());

        String payload = payloadCaptor.getValue();
        assertNotNull(payload);
        JsonNode envelope = mapper.readTree(payload);
        assertEquals(messageId.toString(), envelope.path("message_id").asText());
        assertEquals(TRANSFER_ID.toString(), envelope.path("transaction_id").asText());
        assertEquals(commands.operationId("s2-release", TRANSFER_ID).toString(),
                envelope.path("operation_id").asText());
        assertEquals("ReleaseFunds.v3", envelope.path("message_type").asText());

        verify(outbox).enqueue(messageId, TRANSFER_ID,
                SagaCommandService.S2_RELEASE_TOPIC, TRANSFER_ID.toString(), payload);
    }

    @Test
    void externalTransferCommandPersistsStableIdentityAndCanonicalPayload() throws Exception {
        Transfer transfer = externalTransfer();
        UUID firstMessageId = commands.enqueueExternalTransfer(transfer);
        UUID secondMessageId = commands.enqueueExternalTransfer(transfer);

        assertEquals(firstMessageId, secondMessageId);

        // S5 commands are persisted only through the transactional outbox.
        verifyNoInteractions(steps);

        ArgumentCaptor<String> payloadCaptor = ArgumentCaptor.forClass(String.class);

        verify(outbox, times(2)).enqueue(
                eq(firstMessageId),
                eq(TRANSFER_ID),
                eq(edu.softwarelab.starter.messaging.S5ExternalTransferProducer.TOPIC),
                eq(TRANSFER_ID.toString()),
                payloadCaptor.capture());

        String firstPayload = payloadCaptor.getAllValues().get(0);
        String secondPayload = payloadCaptor.getAllValues().get(1);
        JsonNode firstEnvelope = mapper.readTree(firstPayload);
        JsonNode secondEnvelope = mapper.readTree(secondPayload);

        assertEquals(firstEnvelope.path("message_id").asText(), secondEnvelope.path("message_id").asText());
        assertEquals(firstEnvelope.path("transaction_id").asText(), secondEnvelope.path("transaction_id").asText());
        assertEquals(firstEnvelope.path("operation_id").asText(), secondEnvelope.path("operation_id").asText());
        assertEquals(firstEnvelope.path("message_type").asText(), secondEnvelope.path("message_type").asText());
        assertEquals(firstEnvelope.path("data"), secondEnvelope.path("data"));

        assertEquals(firstMessageId.toString(), firstEnvelope.path("message_id").asText());
        assertEquals(TRANSFER_ID.toString(), firstEnvelope.path("transaction_id").asText());
        assertEquals(commands.operationId("s5-external-transfer", TRANSFER_ID).toString(),
                firstEnvelope.path("operation_id").asText());

        assertEquals("ExecuteExternalTransfer.v3", firstEnvelope.path("message_type").asText());
        assertEquals(IBAN, firstEnvelope.path("data").path("dest_iban").asText());
        assertEquals(2_500_000L, firstEnvelope.path("data").path("amount").asLong());
        assertEquals("IRR", firstEnvelope.path("data").path("currency").asText());
        assertEquals("RTGS", firstEnvelope.path("data").path("settlement_type").asText());
    }

    @Test
    void externalTransferCommandDoesNotCreateAnS2SagaStep() {
        Transfer transfer = externalTransfer();
        UUID messageId = commands.enqueueExternalTransfer(transfer);

        org.mockito.Mockito.verifyNoInteractions(steps);
        verify(outbox).enqueue(eq(messageId), eq(TRANSFER_ID),
                eq(edu.softwarelab.starter.messaging.S5ExternalTransferProducer.TOPIC),
                eq(TRANSFER_ID.toString()), anyString());
    }

    private static Transfer externalTransfer() {
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        return new Transfer(TRANSFER_ID, "001200456789", null, IBAN,
                UUID.randomUUID(), null, 2_500_000L, "IRR", TransferStatus.CLEARING,
                false, "KAN-102 command persistence test", "kan102-command-persistence",
                CORRELATION_ID, "a".repeat(64), "APPROVE", null, null, now, now, 4L);
    }
}
