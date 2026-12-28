package edu.softwarelab.starter.api;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;

import com.fasterxml.jackson.databind.ObjectMapper;
import edu.softwarelab.starter.messaging.MessageEnvelope;
import edu.softwarelab.starter.security.S5WebhookSignatureVerifier;
import edu.softwarelab.starter.security.WebhookSignature;
import edu.softwarelab.starter.service.S5SettlementResultService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class S5SettlementWebhookControllerTest {
    private static final UUID EVENT_ID =
            UUID.fromString("0192f5a0-8a11-7b6c-8e4d-1a2b3c4d5e6f");
    private static final UUID CORRELATION_ID =
            UUID.fromString("f18c2e22-80c8-4e1f-bc73-1ccfc21d1c9f");
    private static final String SECRET = "test-s5-webhook-secret-with-at-least-32-bytes";

    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    private S5SettlementResultService results;
    private S5SettlementWebhookController controller;
    private byte[] rawBody;

    @BeforeEach
    void setUp() throws Exception {
        results = mock(S5SettlementResultService.class);
        controller = new S5SettlementWebhookController(results,
                new S5WebhookSignatureVerifier(SECRET, ""), mapper);
        rawBody = mapper.writeValueAsBytes(envelope());
    }

    @Test
    void returns200AfterDurableFirstDelivery() throws Exception {
        when(results.receive(eq(EVENT_ID), any(MessageEnvelope.class)))
                .thenReturn(S5SettlementResultService.Outcome.APPLIED);

        var response = deliver(EVENT_ID.toString(), CORRELATION_ID.toString(), rawBody, sign(rawBody));

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertNotNull(response.getBody());
        assertEquals(EVENT_ID, response.getBody().event_id());
        assertEquals("APPLIED", response.getBody().result());
        assertFalse(response.getBody().duplicate());
        verify(results).receive(eq(EVENT_ID), any(MessageEnvelope.class));
    }

    @Test
    void returns200ForDuplicateDeliveryWithoutSecondBusinessEffect() throws Exception {
        when(results.receive(eq(EVENT_ID), any(MessageEnvelope.class)))
                .thenReturn(S5SettlementResultService.Outcome.DUPLICATE);

        var response = deliver(EVENT_ID.toString(), CORRELATION_ID.toString(), rawBody, sign(rawBody));

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertEquals("DUPLICATE", response.getBody().result());
        assertTrue(response.getBody().duplicate());
    }

    @Test
    void rejectsMissingOrInvalidSignatureBeforeProcessingEvent() {
        assertThrows(S5WebhookSignatureVerifier.UnauthorizedWebhookSignatureException.class,
                () -> deliver(EVENT_ID.toString(), CORRELATION_ID.toString(), rawBody, null));
        assertThrows(S5WebhookSignatureVerifier.UnauthorizedWebhookSignatureException.class,
                () -> deliver(EVENT_ID.toString(), CORRELATION_ID.toString(), rawBody, "Bearer " + SECRET));
        verifyNoInteractions(results);
    }

    @Test
    void rejectsTamperedRawBodyBeforeJsonProcessing() throws Exception {
        byte[] tampered = new String(rawBody, StandardCharsets.UTF_8).replace("PENDING", "APPLIED")
                .getBytes(StandardCharsets.UTF_8);
        assertThrows(S5WebhookSignatureVerifier.UnauthorizedWebhookSignatureException.class,
                () -> deliver(EVENT_ID.toString(), CORRELATION_ID.toString(), tampered, sign(rawBody)));
        verifyNoInteractions(results);
    }

    @Test
    void rejectsExpiredSignature() {
        String expired = WebhookSignature.sign(SECRET.getBytes(StandardCharsets.UTF_8), rawBody,
                Instant.now().minusSeconds(6 * 60));
        assertThrows(S5WebhookSignatureVerifier.UnauthorizedWebhookSignatureException.class,
                () -> deliver(EVENT_ID.toString(), CORRELATION_ID.toString(), rawBody, expired));
        verifyNoInteractions(results);
    }

    @Test
    void rejectsEventIdHeaderThatDoesNotMatchEnvelopeMessageId() {
        assertThrows(IllegalArgumentException.class,
                () -> deliver(UUID.randomUUID().toString(), CORRELATION_ID.toString(), rawBody, sign(rawBody)));
        verifyNoInteractions(results);
    }

    @Test
    void rejectsMissingOrMismatchedCorrelationHeader() {
        assertThrows(IllegalArgumentException.class,
                () -> deliver(EVENT_ID.toString(), null, rawBody, sign(rawBody)));
        assertThrows(IllegalArgumentException.class,
                () -> deliver(EVENT_ID.toString(), UUID.randomUUID().toString(), rawBody, sign(rawBody)));
        verifyNoInteractions(results);
    }

    @Test
    void eventIdMustBeValidUuid() {
        assertThrows(IllegalArgumentException.class,
                () -> deliver("not-a-uuid", CORRELATION_ID.toString(), rawBody, sign(rawBody)));
        verifyNoInteractions(results);
    }

    private org.springframework.http.ResponseEntity<S5SettlementWebhookController.WebhookReceipt> deliver(
            String eventId, String correlationId, byte[] body, String signature) {
        return controller.receiveSettlement(eventId, correlationId, signature, body);
    }

    private String sign(byte[] body) {
        return WebhookSignature.sign(SECRET.getBytes(StandardCharsets.UTF_8), body, Instant.now());
    }

    private static MessageEnvelope envelope() {
        return MessageEnvelope.builder()
                .messageId(EVENT_ID)
                .schemaVersion("3.0")
                .transactionId(UUID.fromString("0192f5a0-7c1e-7d3a-9b2f-3c4d5e6f7a8b"))
                .correlationId(CORRELATION_ID)
                .causationId(UUID.fromString("810e79bb-5651-3a10-9df5-708ea0f0776d"))
                .producer("S5-STL")
                .messageType("ExecuteExternalTransferResult.v3")
                .operationId(UUID.fromString("14f6d8b4-63b0-3db3-b7c0-d2423ae0f290"))
                .outcome("PENDING")
                .build();
    }
}
