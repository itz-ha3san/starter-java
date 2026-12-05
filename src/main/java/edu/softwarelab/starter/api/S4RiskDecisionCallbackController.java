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
    public ResponseEntity<?> receiveManualRiskDecision(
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
        if (deliveryId.version() != 7 || deliveryId.variant() != 2
                || !deliveryId.toString().equalsIgnoreCase(idempotencyKey)) {
            throw new IllegalArgumentException("Idempotency-Key must be a canonical S4 delivery_id UUIDv7");
        }
        if (request.decisionId() == null || request.decisionId().version() != 7
                || request.decisionId().variant() != 2) {
            throw new IllegalArgumentException("decision_id must be an S4-generated UUIDv7");
        }
        if (correlationId.isBlank() || correlationId.length() > 64) {
            throw new IllegalArgumentException("X-Correlation-ID must contain 1 to 64 characters");
        }
        if (!transactionId.equals(request.transactionId())) {
            throw new IllegalArgumentException("transaction_id in the path and body must match");
        }

        S4ManualRiskDecisionService.Outcome outcome = service.receive(
                transactionId, deliveryId, request, correlationId);
        if (outcome == S4ManualRiskDecisionService.Outcome.NOT_READY) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .contentType(org.springframework.http.MediaType.APPLICATION_PROBLEM_JSON)
                    .body(problem(503, "SERVICE_UNAVAILABLE",
                            "Initial risk assessment is not committed in S3 yet", correlationId));
        }
        if (outcome == S4ManualRiskDecisionService.Outcome.LATE) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .contentType(org.springframework.http.MediaType.APPLICATION_PROBLEM_JSON)
                    .body(problem(409, "REVIEW_EXPIRED",
                            "The transfer review deadline has expired; the decision was recorded for audit only", correlationId));
        }
        if (outcome == S4ManualRiskDecisionService.Outcome.CONFLICT) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .contentType(org.springframework.http.MediaType.APPLICATION_PROBLEM_JSON)
                    .body(problem(409, "CONFLICT",
                            "The callback does not match the currently open S4 review", correlationId));
        }
        return ResponseEntity.ok().build();
    }

    private static org.springframework.http.ProblemDetail problem(int status, String code, String detail, String correlationId) {
        org.springframework.http.ProblemDetail result =
                org.springframework.http.ProblemDetail.forStatusAndDetail(
                        org.springframework.http.HttpStatusCode.valueOf(status), detail);
        result.setType(java.net.URI.create("https://errors.labbank.example/" + code.toLowerCase()));
        result.setTitle(status == 503 ? "Service temporarily unavailable" : "Risk decision conflict");
        result.setProperty("code", code);
        result.setProperty("correlation_id", correlationId);
        return result;
    }
}
