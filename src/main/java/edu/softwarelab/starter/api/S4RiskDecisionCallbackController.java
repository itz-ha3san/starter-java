package edu.softwarelab.starter.api;

import java.util.UUID;

import edu.softwarelab.starter.service.S4ManualRiskDecisionService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** S4-RSK -> S3-PAY US-07 callback endpoint. */
@RestController
@RequestMapping("/api/v1")
public class S4RiskDecisionCallbackController {

    private final S4ManualRiskDecisionService service;

    public S4RiskDecisionCallbackController(S4ManualRiskDecisionService service) {
        this.service = service;
    }

    @PostMapping("/transfers/{transactionId}/risk-decision")
    public ResponseEntity<Void> receiveManualRiskDecision(
            @PathVariable UUID transactionId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestHeader("X-Correlation-ID") String correlationId,
            @Valid @RequestBody S4ManualRiskDecisionRequest request) {
        UUID deliveryId;
        try {
            deliveryId = UUID.fromString(idempotencyKey);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("Idempotency-Key must be S4 delivery_id UUIDv7");
        }
        if (deliveryId.version() != 7) {
            throw new IllegalArgumentException("Idempotency-Key must be S4 delivery_id UUIDv7");
        }
        if (correlationId.isBlank() || correlationId.length() > 64) {
            throw new IllegalArgumentException("X-Correlation-ID must contain 1 to 64 characters");
        }
        if (!transactionId.equals(request.transactionId())) {
            throw new IllegalArgumentException("transaction_id in the path and body must match");
        }

        S4ManualRiskDecisionService.Outcome outcome = service.receive(
                transactionId, deliveryId, request, correlationId);
        if (outcome == S4ManualRiskDecisionService.Outcome.LATE
                || outcome == S4ManualRiskDecisionService.Outcome.CONFLICT) {
            return ResponseEntity.status(HttpStatus.CONFLICT).build();
        }
        return ResponseEntity.ok().build();
    }
}
