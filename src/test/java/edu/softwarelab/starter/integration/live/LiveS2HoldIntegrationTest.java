package edu.softwarelab.starter.integration.live;

import static org.junit.jupiter.api.Assertions.*;

import java.net.http.HttpResponse;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

@EnabledIfEnvironmentVariable(named = "LABBANK_LIVE_TESTS", matches = "true")
class LiveS2HoldIntegrationTest extends LiveIntegrationTestSupport {
    private static final int MAX_ATTEMPTS = 60;
    private static final long POLL_INTERVAL_MS = 500;

    @Test
    void shouldSendRealHoldRequestToS2AndHandleInsufficientFunds() throws Exception {
        String token = login();

        String idempotencyKey = "live-s2-hold-" + UUID.randomUUID();
        String requestBody = createTransferRequestBody("Live real S2 Hold test " + UUID.randomUUID());

        HttpResponse<String> creation = createTransfer(token, idempotencyKey, requestBody);
        assertCreated(creation, "Transfer creation must succeed");

        JsonNode created = json.readTree(creation.body());
        String transferId = created.path("id").asText();
        assertFalse(transferId.isBlank(), "S3 must return a transfer ID");

        assertTrue(created.path("is_internal").asBoolean(), "This scenario must use an internal transfer");

        JsonNode latestTransfer = null;
        JsonNode latestEvents = null;

        for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
            HttpResponse<String> eventsResponse = getTransferEvents(token, transferId);
            assertEquals(200, eventsResponse.statusCode(), "GET transfer events must succeed");
            latestEvents = json.readTree(eventsResponse.body()).path("data");
            HttpResponse<String> transferResponse = getTransfer(token, transferId);
            assertEquals(200, transferResponse.statusCode(), "GET transfer must succeed");

            latestTransfer = json.readTree(transferResponse.body());
            JsonNode riskEvent = findEvent(latestEvents, "RISK_ASSESSED");

            if (riskEvent != null) {
                JsonNode riskPayload = readPayload(riskEvent);

                assertEquals("APPROVE",
                        riskPayload.path("decision").asText(),
                        "S4 must approve the transfer before S3 calls S2");
            }

            JsonNode holdRequested = findEvent(latestEvents, "FUNDS_HOLD_REQUESTED");
            JsonNode transferFailed = findEvent(latestEvents, "TRANSFER_FAILED");

            boolean holdFailed = "HOLD_FAILED".equals(latestTransfer.path("status").asText());

            if (riskEvent != null && holdRequested != null
                    && transferFailed != null && holdFailed) {

                JsonNode holdPayload = readPayload(holdRequested);
                JsonNode failurePayload = readPayload(transferFailed);

                assertEquals("S2_REST",
                        holdPayload.path("transport").asText(),
                        "Hold request must use the real S2 REST transport");

                assertEquals("S2_REST",
                        failurePayload.path("transport").asText(),
                        "Failure must originate from the S2 REST flow");

                assertEquals("INSUFFICIENT_FUNDS",
                        failurePayload.path("reason_code").asText(),
                        "S3 must persist the actual S2 rejection reason");

                assertEquals("HOLD_FAILED",
                        latestTransfer.path("status").asText(),
                        "Transfer must reach HOLD_FAILED after S2 rejection");

                return;
            }

            Thread.sleep(POLL_INTERVAL_MS);
        }

        fail("Real S2 Hold rejection was not completed. Last status: "
                + (latestTransfer == null ? "unknown" : latestTransfer.path("status").asText())
                + ". Last events: "
                + (latestEvents == null ? "unknown" : latestEvents.toPrettyString()));
    }

    private JsonNode findEvent(JsonNode events, String eventType) {
        for (JsonNode event : events)
            if (eventType.equals(event.path("eventType").asText()))
                return event;
        return null;
    }

    private JsonNode readPayload(JsonNode event) throws Exception {
        return json.readTree(event.path("payload").asText());
    }
}
