package edu.softwarelab.starter.api;

import java.util.UUID;

import edu.softwarelab.starter.messaging.MessageEnvelope;
import edu.softwarelab.starter.security.ServiceTokenValidator;
import edu.softwarelab.starter.service.S5SettlementResultService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * S3's idempotent S5 settlement Webhook receiver required by Session 09.
 *
 * <p>The provider must reuse X-LabBank-Event-Id and the exact envelope on every
 * retry. The event header equals envelope.message_id so Kafka/Webhook redelivery
 * of the same S5 event converges on one inbox key.
 *
 * <p>HTTP delivery requires the dedicated S5_WEBHOOK_BEARER_TOKEN. The same
 * secret must be provisioned to S5 through the approved secret manager and
 * all traffic must be transported over HTTPS; customer JWTs are not accepted.
 */
@RestController
@RequestMapping("/api/v1/webhooks/s5")
public class S5SettlementWebhookController {

    private final S5SettlementResultService settlementResults;
    private final ServiceTokenValidator serviceTokenValidator;

    public S5SettlementWebhookController(S5SettlementResultService settlementResults,
                                         ServiceTokenValidator serviceTokenValidator) {
        this.settlementResults = settlementResults;
        this.serviceTokenValidator = serviceTokenValidator;
    }

    @PostMapping("/settlement")
    public ResponseEntity<WebhookReceipt> receiveSettlement(
            @RequestHeader("X-LabBank-Event-Id") UUID eventId,
            @RequestHeader(value = "X-Correlation-ID", required = false) String correlationId,
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestBody MessageEnvelope envelope) {
        serviceTokenValidator.requireS5WebhookToken(authorization);
        if (envelope == null) throw new IllegalArgumentException("Webhook body is required");
        if (correlationId != null && !correlationId.isBlank()
                && envelope.getCorrelationId() != null
                && !correlationId.equals(envelope.getCorrelationId().toString())) {
            throw new IllegalArgumentException("X-Correlation-ID must match envelope.correlation_id");
        }
        S5SettlementResultService.Outcome result = settlementResults.receive(eventId, envelope);
        return ResponseEntity.ok(new WebhookReceipt(
                eventId, result.name(), result == S5SettlementResultService.Outcome.DUPLICATE));
    }

    public record WebhookReceipt(UUID event_id, String result, boolean duplicate) { }
}
