package edu.softwarelab.starter.integration.live;

import static org.junit.jupiter.api.Assertions.*;

import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

@EnabledIfEnvironmentVariable(named = "LABBANK_LIVE_TESTS", matches = "true")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class LiveS2HoldIntegrationTest extends LiveIntegrationTestSupport {
    private static final int MAX_ATTEMPTS = 60;
    private static final long POLL_INTERVAL_MS = 500;

    private static final long SUCCESS_AMOUNT = 1_000L;
    private static final long INSUFFICIENT_AMOUNT = 2_489_001L;
    private static final long CONCURRENT_AMOUNT = 1_244_501L;

    @Test @Order(1)
    void shouldCompleteFundedInternalTransfer() throws Exception {
        String token = login();

        TransferResult result = createTransfer(token, SUCCESS_AMOUNT, "Live funded transfer");
        CompletedTransfer completed = awaitTerminal(token, result.transferId());

        assertRiskApproved(completed);
        assertHoldRequested(completed.events());
        assertEquals("SETTLED", completed.status(), "Approved transfer with sufficient funds must settle");

        assertNotNull(findEvent(completed.events(), "FUNDS_HELD"),
                "S2 hold confirmation must be recorded by S3");

        assertNotNull(findEvent(completed.events(), "FUNDS_CAPTURED"),
                "S2 capture confirmation must be recorded by S3");

        assertNotNull(findEvent(completed.events(), "TRANSFER_SETTLED"),
                "S3 must record the final settlement event");
    }

    @Test @Order(2)
    void shouldHandleS2InsufficientFundsRejection() throws Exception {
        String token = login();

        TransferResult result = createTransfer(token, INSUFFICIENT_AMOUNT, "Live insufficient funds transfer");
        CompletedTransfer completed = awaitTerminal(token, result.transferId());

        assertRiskApproved(completed);
        assertHoldRequested(completed.events());

        assertEquals("HOLD_FAILED", completed.status(),
                "S3 must reject the transfer after S2 reports insufficient funds");

        JsonNode failedEvent = findEvent(completed.events(), "TRANSFER_FAILED");
        assertNotNull(failedEvent, "S3 must record TRANSFER_FAILED");

        JsonNode failurePayload = readPayload(failedEvent);

        assertEquals("S2_REST", failurePayload.path("transport").asText(),
                "Failure must originate from the real S2 REST flow");

        assertEquals("INSUFFICIENT_FUNDS", failurePayload.path("reason_code").asText(),
                "S3 must preserve the actual S2 rejection reason");

        assertNull(findEvent(completed.events(), "FUNDS_HELD"),
                "A rejected hold must not be recorded as a successful reservation");
    }

    @Test @Order(3)
    void shouldAllowOnlyOneOfTwoConcurrentTransfersExceedingAvailableBalance() throws Exception {
        String token = login();

        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);

        List<Future<HttpResponse<String>>> futures = new ArrayList<>();

        try {
            for (int i = 0; i < 2; i++) {
                final int transferNumber = i + 1;

                futures.add(executor.submit(() -> {
                    String body = transferRequestBody(CONCURRENT_AMOUNT,
                            "Live concurrent transfer " + transferNumber);

                    ready.countDown();

                    if (!start.await(10, TimeUnit.SECONDS))
                        throw new IllegalStateException("Timed out waiting for concurrent transfer start");

                    return createTransfer(token, "live-s2-concurrent-" + UUID.randomUUID(), body);
                }));
            }

            assertTrue(ready.await(10, TimeUnit.SECONDS),
                    "Both transfer requests must be ready before concurrent start");

            start.countDown();

            List<String> transferIds = new ArrayList<>();

            for (Future<HttpResponse<String>> future : futures) {
                HttpResponse<String> response = future.get(30, TimeUnit.SECONDS);

                assertCreated(response, "Concurrent transfer creation must succeed");

                JsonNode created = json.readTree(response.body());
                String transferId = created.path("id").asText();

                assertFalse(transferId.isBlank(), "S3 must return a transfer ID for each request");
                assertTrue(created.path("is_internal").asBoolean(), "Both transfers must be internal");
                transferIds.add(transferId);
            }

            List<CompletedTransfer> completed = new ArrayList<>();

            for (String transferId : transferIds)
                completed.add(awaitTerminal(token, transferId));

            int settledCount = 0;
            int holdFailedCount = 0;
            int fundsHeldCount = 0;

            for (CompletedTransfer transfer : completed) {
                assertRiskApproved(transfer);
                assertHoldRequested(transfer.events());

                if ("SETTLED".equals(transfer.status())) {
                    settledCount++;

                    assertNotNull(findEvent(transfer.events(), "FUNDS_HELD"),
                            "Successful transfer must have a FUNDS_HELD event");

                    assertNotNull(findEvent(transfer.events(), "FUNDS_CAPTURED"),
                            "Successful transfer must have a FUNDS_CAPTURED event");
                }
                else if ("HOLD_FAILED".equals(transfer.status())) {
                    holdFailedCount++;
                    JsonNode failedEvent = findEvent(transfer.events(), "TRANSFER_FAILED");
                    assertNotNull(failedEvent, "Rejected transfer must have TRANSFER_FAILED");

                    assertEquals("INSUFFICIENT_FUNDS",
                            readPayload(failedEvent).path("reason_code").asText(),
                            "The losing transfer must fail due to insufficient funds");
                }
                else
                    fail("Unexpected concurrent transfer status: " + transfer.status());

                if (findEvent(transfer.events(), "FUNDS_HELD") != null)
                    fundsHeldCount++;
            }

            assertEquals(1, settledCount,
                    "Exactly one concurrent transfer must settle");

            assertEquals(1, holdFailedCount,
                    "Exactly one concurrent transfer must fail at the hold step");

            assertEquals(1, fundsHeldCount,
                    "Only one transfer may successfully reserve the available funds");

        } finally {
            start.countDown();
            executor.shutdownNow();

            assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS),
                    "Concurrent transfer workers must terminate");
        }
    }

    private TransferResult createTransfer(String token, long amount, String description)
            throws Exception {

        String body = transferRequestBody(amount, description);
        String idempotencyKey = "live-s2-" + UUID.randomUUID();

        HttpResponse<String> response = createTransfer(token, idempotencyKey, body);

        assertCreated(response, "Transfer creation must succeed");

        JsonNode created = json.readTree(response.body());
        String transferId = created.path("id").asText();

        assertFalse(transferId.isBlank(), "S3 must return a transfer ID");
        assertTrue(created.path("is_internal").asBoolean(),
                "This test requires an internal transfer");

        return new TransferResult(transferId);
    }

    private String transferRequestBody(long amount, String description) throws Exception {
        ObjectNode body = createTransferRequest(description);
        body.put("amount", amount);

        return json.writeValueAsString(body);
    }

    private CompletedTransfer awaitTerminal(String token, String transferId) throws Exception {
        JsonNode latestTransfer = null;
        JsonNode latestEvents = null;

        for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
            HttpResponse<String> transferResponse = getTransfer(token, transferId);
            assertEquals(200, transferResponse.statusCode(), "GET transfer must succeed");
            latestTransfer = json.readTree(transferResponse.body());

            HttpResponse<String> eventsResponse = getTransferEvents(token, transferId);

            assertEquals(200, eventsResponse.statusCode(), "GET transfer events must succeed");

            latestEvents = json.readTree(eventsResponse.body()).path("data");

            assertTrue(latestEvents.isArray(), "Transfer events response must contain a data array");

            String status = latestTransfer.path("status").asText();

            if (List.of(
                    "SETTLED",
                    "HOLD_FAILED",
                    "FAILED",
                    "REVERSED",
                    "RISK_REJECTED",
                    "RISK_MANUAL_REVIEW").contains(status))
                return new CompletedTransfer(status, latestTransfer, latestEvents);

            Thread.sleep(POLL_INTERVAL_MS);
        }

        fail("Transfer did not reach a terminal state. Last status: "
                + (latestTransfer == null ? "unknown" : latestTransfer.path("status").asText())
                + ". Last events: "
                + (latestEvents == null ? "unknown" : latestEvents.toPrettyString()));

        throw new AssertionError("Unreachable");
    }

    private void assertRiskApproved(CompletedTransfer transfer) throws Exception {
        JsonNode riskEvent = findEvent(transfer.events(), "RISK_ASSESSED");

        assertNotNull(riskEvent, "S3 must record the risk assessment result received from S4");

        JsonNode riskPayload = readPayload(riskEvent);

        assertEquals("APPROVE", riskPayload.path("decision").asText(),
                "These scenarios require an APPROVE decision from S4");

        assertEquals("RISK_APPROVED", riskPayload.path("next_status").asText(),
                "S3 must map the S4 decision to RISK_APPROVED");

        assertEquals("APPROVE",
                transfer.transfer().path("risk_decision").asText(),
                "Transfer risk_decision must match the recorded S4 decision");
    }

    private void assertHoldRequested(JsonNode events) throws Exception {
        JsonNode holdRequested = findEvent(events, "FUNDS_HOLD_REQUESTED");

        assertNotNull(holdRequested, "S3 must request a funds hold after S4 approval");

        JsonNode payload = readPayload(holdRequested);

        assertEquals("S2_REST", payload.path("transport").asText(),
                "S3 must use the configured S2 REST transport");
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

    private record TransferResult(String transferId) {}
    private record CompletedTransfer(String status, JsonNode transfer, JsonNode events) {}
}
