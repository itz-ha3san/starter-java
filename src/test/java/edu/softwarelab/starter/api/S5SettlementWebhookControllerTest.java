package edu.softwarelab.starter.api;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.util.UUID;

import edu.softwarelab.starter.messaging.MessageEnvelope;
import edu.softwarelab.starter.service.S5SettlementResultService;
import edu.softwarelab.starter.security.ServiceTokenValidator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class S5SettlementWebhookControllerTest {
    private static final UUID EVENT_ID =
            UUID.fromString("0192f5a0-8a11-7b6c-8e4d-1a2b3c4d5e6f");
    private static final UUID CORRELATION_ID =
            UUID.fromString("f18c2e22-80c8-4e1f-bc73-1ccfc21d1c9f");
    private static final String S5_SECRET = "test-s5-webhook-service-token-0123456789";
    private static final String NEIGHBOR_SECRET = "test-neighbor-service-token-0123456789";
    private static final String AUTHORIZATION = "Bearer " + S5_SECRET;

    private S5SettlementResultService results;
    private S5SettlementWebhookController controller;

    @BeforeEach
    void setUp() {
        results = mock(S5SettlementResultService.class);
        controller = new S5SettlementWebhookController(results,
                new ServiceTokenValidator(S5_SECRET, NEIGHBOR_SECRET));
    }

    @Test
    void returns200AfterDurableFirstDelivery() {
        MessageEnvelope envelope = envelope();
        when(results.receive(EVENT_ID, envelope))
                .thenReturn(S5SettlementResultService.Outcome.APPLIED);

        var response = controller.receiveSettlement(
                EVENT_ID, CORRELATION_ID.toString(), AUTHORIZATION, envelope);

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertNotNull(response.getBody());
        assertEquals(EVENT_ID, response.getBody().event_id());
        assertEquals("APPLIED", response.getBody().result());
        assertFalse(response.getBody().duplicate());
        verify(results).receive(EVENT_ID, envelope);
    }

    @Test
    void returns200ForDuplicateDeliveryWithoutSecondBusinessEffect() {
        MessageEnvelope envelope = envelope();
        when(results.receive(EVENT_ID, envelope))
                .thenReturn(S5SettlementResultService.Outcome.DUPLICATE);

        var response = controller.receiveSettlement(
                EVENT_ID, CORRELATION_ID.toString(), AUTHORIZATION, envelope);

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertEquals("DUPLICATE", response.getBody().result());
        assertTrue(response.getBody().duplicate());
    }

    @Test
    void rejectsCorrelationHeaderThatDoesNotMatchEnvelope() {
        MessageEnvelope envelope = envelope();

        assertThrows(IllegalArgumentException.class,
                () -> controller.receiveSettlement(EVENT_ID, UUID.randomUUID().toString(), AUTHORIZATION, envelope));

        verifyNoInteractions(results);
    }

    @Test
    void requiresAnEnvelopeBody() {
        assertThrows(IllegalArgumentException.class,
                () -> controller.receiveSettlement(EVENT_ID, null, AUTHORIZATION, null));
        verifyNoInteractions(results);
    }

    @Test
    void rejectsMissingOrInvalidServiceTokenBeforeProcessingTheEvent() {
        MessageEnvelope envelope = envelope();

        assertThrows(ServiceTokenValidator.UnauthorizedServiceTokenException.class,
                () -> controller.receiveSettlement(EVENT_ID, CORRELATION_ID.toString(), null, envelope));
        assertThrows(ServiceTokenValidator.UnauthorizedServiceTokenException.class,
                () -> controller.receiveSettlement(EVENT_ID, CORRELATION_ID.toString(),
                        "Bearer wrong-service-token-0123456789abcdef", envelope));

        verifyNoInteractions(results);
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
