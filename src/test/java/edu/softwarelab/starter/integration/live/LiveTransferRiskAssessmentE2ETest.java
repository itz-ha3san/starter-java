package edu.softwarelab.starter.integration.live;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.http.HttpResponse;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

@EnabledIfEnvironmentVariable(named = "LABBANK_LIVE_TESTS", matches = "true")
class LiveTransferRiskAssessmentE2ETest extends LiveIntegrationTestSupport {
    private static final int MAX_ATTEMPTS = 60;
    private static final long POLL_INTERVAL_MS = 500;

    @Test
    void shouldCreateInternalTransferAndCompleteRiskAssessment() throws Exception {
        String token = login();
        String idempotencyKey = "live-internal-" + UUID.randomUUID();
        String requestBody = createTransferRequestBody("Live internal transfer " + UUID.randomUUID());
        HttpResponse<String> response = createTransfer(token, idempotencyKey, requestBody);

        assertCreated(response, "Internal transfer creation must succeed");

        JsonNode created = json.readTree(response.body());
        String transferId = created.path("id").asText();

        assertFalse(transferId.isBlank(), "S3 must return a transfer ID");

        assertTrue(created.path("is_internal").asBoolean(),
                "Transfer must be classified as internal");

        assertFalse(created.path("destination_sheba").asText().isBlank(),
                "Internal transfer must have destination_sheba");

        assertTrue(created.path("dest_iban").isMissingNode()
                        || created.path("dest_iban").isNull(),
                "Internal transfer must not have dest_iban");

        CompletedFlow flow = awaitRiskAssessment(token, transferId);

        assertTrue(containsEvent(flow.events(), "CREATED"),
                "CREATED event must be recorded");
        assertTrue(containsEvent(flow.events(), "RISK_ASSESSMENT_REQUESTED"),
                "Risk assessment request event must be recorded");

        assertRiskAssessmentCompleted(flow.transfer(), flow.events());

        assertTrue(flow.transfer().path("is_internal").asBoolean(),
                "Transfer must remain internal after risk assessment");
    }

    @Test
    void shouldCreateTransferViaPublicApiAndCompleteRiskAssessment() throws Exception {
        String token = login();
        String idempotencyKey = "live-public-" + UUID.randomUUID();
        String requestBody = createTransferRequestBody(
                "Live public API flow " + UUID.randomUUID());

        HttpResponse<String> response = createTransfer(token, idempotencyKey, requestBody);

        assertCreated(response, "Public transfer creation must succeed");

        JsonNode created = json.readTree(response.body());
        String transferId = created.path("id").asText();
        String correlationId = created.path("correlation_id").asText();

        assertFalse(transferId.isBlank(), "S3 must return a transfer ID");
        assertFalse(correlationId.isBlank(),
                "S3 must return a correlation ID");

        CompletedFlow flow = awaitRiskAssessment(token, transferId);

        assertEquals(transferId, flow.transfer().path("id").asText(),
                "GET transfer must return the created transfer");
        assertEquals(correlationId,
                flow.transfer().path("correlation_id").asText(),
                "Correlation ID must remain unchanged");

        assertTrue(containsEvent(flow.events(), "CREATED"),
                "S3 must record the transfer creation event");
        assertTrue(containsEvent(flow.events(), "RISK_ASSESSMENT_REQUESTED"),
                "S3 must request risk assessment from S4");

        assertRiskAssessmentCompleted(flow.transfer(), flow.events());
    }

    private CompletedFlow awaitRiskAssessment(String token, String transferId) throws Exception {
        JsonNode latestTransfer = null;
        JsonNode latestEvents = null;

        for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
            HttpResponse<String> eventsResponse = getTransferEvents(token, transferId);
            assertEquals(200, eventsResponse.statusCode(), "GET transfer events must succeed");
            latestEvents = json.readTree(eventsResponse.body()).path("data");
            HttpResponse<String> transferResponse = getTransfer(token, transferId);
            assertEquals(200, transferResponse.statusCode(), "GET transfer must succeed");

            latestTransfer = json.readTree(transferResponse.body());
            if (containsEvent(latestEvents, "RISK_ASSESSED"))
                return new CompletedFlow(latestTransfer, latestEvents);

            Thread.sleep(POLL_INTERVAL_MS);
        }

        assertNotNull(latestTransfer);
        assertNotNull(latestEvents);

        assertTrue(containsEvent(latestEvents, "RISK_ASSESSED"),
                "S4 risk assessment did not complete within the expected time. "
                        + "Last transfer status: "
                        + latestTransfer.path("status").asText());

        throw new AssertionError("Unreachable");
    }

    private void assertRiskAssessmentCompleted(JsonNode transfer, JsonNode events) throws Exception {
        JsonNode riskEvent = null;

        for (JsonNode event : events)
            if ("RISK_ASSESSED".equals(event.path("eventType").asText())) {
                riskEvent = json.readTree(event.path("payload").asText());
                break;
            }

        assertNotNull(riskEvent, "S3 must record the S4 assessment result");
        String decision = riskEvent.path("decision").asText();
        String nextStatus = riskEvent.path("next_status").asText();
        assertFalse(decision.isBlank(), "Risk assessment event must contain the S4 decision");

        String expectedStatus = switch (decision) {
            case "APPROVE" -> "RISK_APPROVED";
            case "REVIEW" -> "RISK_MANUAL_REVIEW";
            case "REJECT" -> "RISK_REJECTED";
            default -> throw new AssertionError("Unexpected S4 risk decision: " + decision);
        };

        assertEquals(expectedStatus, nextStatus, "Initial S3 status must match the S4 risk decision");

        assertEquals(decision, transfer.path("risk_decision").asText(),
                "Transfer risk decision must match the recorded S4 decision");

        String currentStatus = transfer.path("status").asText();

        if ("APPROVE".equals(decision)) {
            assertTrue(switch (currentStatus) {
                case "RISK_APPROVED", "HOLDING", "HOLD_FAILED",
                     "FUNDS_RESERVED", "CLEARING", "EXECUTING",
                     "COMPENSATING", "SETTLED", "FAILED", "REVERSED" -> true;
                default -> false;
            }, "Transfer must be in a valid state after an APPROVE decision");
        }
        else
            assertEquals(expectedStatus, currentStatus, "Transfer status must match the REVIEW or REJECT decision");
    }

    private record CompletedFlow(JsonNode transfer, JsonNode events) {}
}
