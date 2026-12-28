package edu.softwarelab.starter.api;

import java.io.IOException;
import java.util.UUID;

import com.fasterxml.jackson.databind.ObjectMapper;
import edu.softwarelab.starter.messaging.MessageEnvelope;
import edu.softwarelab.starter.security.S5WebhookSignatureVerifier;
import edu.softwarelab.starter.service.S5SettlementResultService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Receives authenticated, idempotent S5 settlement-result webhooks. */
@RestController
@RequestMapping("/api/v1/webhooks/s5")
public class S5SettlementWebhookController {

    private final S5SettlementResultService settlementResults;
    private final S5WebhookSignatureVerifier signatureVerifier;
    private final ObjectMapper objectMapper;

    public S5SettlementWebhookController(S5SettlementResultService settlementResults,
            S5WebhookSignatureVerifier signatureVerifier, ObjectMapper objectMapper) {
        this.settlementResults = settlementResults;
        this.signatureVerifier = signatureVerifier;
        this.objectMapper = objectMapper;
    }

    @PostMapping("/settlement")
    public ResponseEntity<WebhookReceipt> receiveSettlement(
            @RequestHeader("X-LabBank-Event-Id") String eventIdHeader,
            @RequestHeader("X-Correlation-ID") String correlationId,
            @RequestHeader(value = "X-LabBank-Signature", required = false) String signature,
            @RequestBody byte[] rawBody) {
        // Verify the exact bytes received on the wire before JSON parsing or re-serialization.
        signatureVerifier.verify(signature, rawBody);

        final UUID eventId;
        final MessageEnvelope envelope;
        try {
            eventId = UUID.fromString(eventIdHeader);
            envelope = objectMapper.readValue(rawBody, MessageEnvelope.class);
        } catch (IllegalArgumentException | IOException ex) {
            throw new IllegalArgumentException("Invalid S5 Webhook event id or JSON body", ex);
        }

        if (envelope.getMessageId() == null || !eventId.equals(envelope.getMessageId())) {
            throw new IllegalArgumentException("X-LabBank-Event-Id must match envelope.message_id");
        }
        if (correlationId == null || correlationId.isBlank()
                || envelope.getCorrelationId() == null
                || !correlationId.equals(envelope.getCorrelationId().toString())) {
            throw new IllegalArgumentException("X-Correlation-ID must match envelope.correlation_id");
        }

        S5SettlementResultService.Outcome result = settlementResults.receive(eventId, envelope);
        return ResponseEntity.ok(new WebhookReceipt(
                eventId, result.name(), result == S5SettlementResultService.Outcome.DUPLICATE));
    }

    public record WebhookReceipt(UUID event_id, String result, boolean duplicate) { }
}
