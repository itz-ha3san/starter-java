package edu.softwarelab.starter.integration.live;

import static org.junit.jupiter.api.Assertions.*;

import java.net.http.HttpResponse;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * Live HTTP integration tests for S3 transfer Idempotency-Key behavior.
 * These tests create real transfers in the running Compose environment.
 */
@EnabledIfEnvironmentVariable(named = "LABBANK_LIVE_TESTS", matches = "true")
class LiveIdempotencyIntegrationTest extends LiveIntegrationTestSupport {

    @Test
    void sameKeyAndSameRequestReplayOriginalTransferAndResponse() throws Exception {
        String token = login();
        String key = "live-idem-same-" + UUID.randomUUID();
        String originalBody = createTransferRequestBody("live idempotency exact replay");
        HttpResponse<String> first = createTransfer(token, key, originalBody);
        assertCreated(first, "Initial transfer creation must succeed");

        JsonNode firstJson = json.readTree(first.body());
        String transferId = firstJson.path("id").asText();
        assertFalse(transferId.isBlank(), "Initial response must contain a transfer ID");

        // Retry with exactly the same HTTP body and the same key.
        HttpResponse<String> exactReplay = createTransfer(token, key, originalBody);
        assertCreated(exactReplay, "An identical request must be accepted as an idempotent replay");
        assertEquals(first.body(), exactReplay.body(), "Exact replay must return the original response body");

        assertTrue(first.headers().firstValue("Location").isPresent(),
                "Initial creation response must contain Location");

        assertEquals(first.headers().firstValue("Location"), exactReplay.headers().firstValue("Location"),
                "Replay must preserve the original Location header");

        assertTrue(first.headers().firstValue("X-Correlation-ID").isPresent(),
                "Initial response must contain X-Correlation-ID");

        assertEquals(first.headers().firstValue("X-Correlation-ID"),
                exactReplay.headers().firstValue("X-Correlation-ID"),
                "Replay must preserve the original correlation ID");

        // Same logical request, but different JSON formatting and field order.
        String reorderedBody = createReorderedRequestBody("live idempotency exact replay");
        assertNotEquals(originalBody, reorderedBody,
                "The two JSON strings should have different textual representations");

        HttpResponse<String> semanticReplay = createTransfer(token, key, reorderedBody);
        assertCreated(semanticReplay, "Equivalent JSON data must be treated as the same request");

        assertEquals(transferId, json.readTree(semanticReplay.body()).path("id").asText(),
                "Equivalent JSON must resolve to the original transfer");
        assertEquals(first.body(), semanticReplay.body(),
                "Canonical replay must return the original response snapshot");

        // Verify that replay did not append another CREATED event.
        JsonNode events = awaitTransferEvents(token, transferId, "CREATED");
        long createdCount = 0;
        for (JsonNode event : events)
            if ("CREATED".equals(event.path("eventType").asText()))
                createdCount++;
        assertEquals(1, createdCount, "Idempotent replay must not append another CREATED event");
    }

    @Test
    void sameKeyWithDifferentRequestBodyReturns409() throws Exception {
        String token = login();
        String key = "live-idem-conflict-" + UUID.randomUUID();
        String originalBody = createTransferRequestBody("live idempotency conflict original");
        HttpResponse<String> first = createTransfer(token, key, originalBody);
        assertCreated(first, "Initial transfer creation must succeed");
        String originalId = json.readTree(first.body()).path("id").asText();

        // Change both amount and description while keeping the same key.
        String changedBody = createChangedRequestBody("live idempotency conflict modified");
        HttpResponse<String> conflict = createTransfer(token, key, changedBody);
        assertEquals(409, conflict.statusCode(),
                "Same key with a different request body must return HTTP 409");

        assertProblemCode(conflict, "IDEMPOTENCY_KEY_REUSED");

        // The original request must still resolve to the original resource.
        HttpResponse<String> originalReplay = createTransfer(token, key, originalBody);
        assertCreated(originalReplay, "The original request must remain replayable after a conflict");

        assertEquals(originalId, json.readTree(originalReplay.body()).path("id").asText(),
                "A conflicting request must not replace the original transfer");

        assertEquals(first.body(), originalReplay.body(),
                "The original response snapshot must remain unchanged");
    }

    @Test
    void sameBodyWithDifferentKeysCreatesDifferentTransfers() throws Exception {
        String token = login();
        String body = createTransferRequestBody("live idempotency different keys");
        HttpResponse<String> first = createTransfer(token, "live-idem-first-" + UUID.randomUUID(), body);
        assertCreated(first, "First transfer creation must succeed");

        HttpResponse<String> second = createTransfer(token, "live-idem-second-" + UUID.randomUUID(), body);
        assertCreated(second, "Second transfer creation must succeed");

        String firstId = json.readTree(first.body()).path("id").asText();
        String secondId = json.readTree(second.body()).path("id").asText();
        assertFalse(firstId.isBlank());
        assertFalse(secondId.isBlank());
        assertNotEquals(firstId, secondId, "Different idempotency keys must create distinct transfers");
    }

    @Test
    void concurrentRequestsWithSameKeyCreateOnlyOneTransfer() throws Exception {
        String token = login();
        String key = "live-idem-concurrent-" + UUID.randomUUID();
        String body = createTransferRequestBody("live idempotency concurrent request");
        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);

        try {
            Future<HttpResponse<String>> firstFuture = executor.submit(() -> {
                ready.countDown();
                start.await();
                return createTransfer(token, key, body);
            });

            Future<HttpResponse<String>> secondFuture = executor.submit(() -> {
                ready.countDown();
                start.await();
                return createTransfer(token, key, body);
            });

            assertTrue(ready.await(10, java.util.concurrent.TimeUnit.SECONDS),
                    "Both requests must be ready before starting");
            start.countDown();

            HttpResponse<String> first = firstFuture.get(45, java.util.concurrent.TimeUnit.SECONDS);
            HttpResponse<String> second = secondFuture.get(45, java.util.concurrent.TimeUnit.SECONDS);
            assertCreated(first, "First concurrent request must succeed");
            assertCreated(second, "Second concurrent request must resolve idempotently");

            String firstId = json.readTree(first.body()).path("id").asText();
            String secondId = json.readTree(second.body()).path("id").asText();
            assertFalse(firstId.isBlank());
            assertEquals(firstId, secondId, "Concurrent requests must return the same canonical transfer");

            assertEquals(first.body(), second.body(),
                    "Concurrent idempotent requests must return the same response snapshot");
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void missingBlankAndOversizedIdempotencyKeysAreRejected() throws Exception {
        String token = login();
        String body = createTransferRequestBody("live idempotency invalid key");

        // Missing header: Spring rejects the request before invoking the controller.
        HttpResponse<String> missingHeader = send(
                java.net.http.HttpRequest.newBuilder()
                        .uri(uri(S3_BASE_URL, "/api/v1/transfers"))
                        .timeout(java.time.Duration.ofSeconds(15))
                        .header("Content-Type", "application/json")
                        .header("Authorization", "Bearer " + token)
                        .POST(java.net.http.HttpRequest.BodyPublishers.ofString(
                                body, java.nio.charset.StandardCharsets.UTF_8))
                        .build()
        );

        assertEquals(400, missingHeader.statusCode(), "Missing Idempotency-Key must return HTTP 400");
        assertProblemCode(missingHeader, "VALIDATION_ERROR");

        // Empty header value.
        HttpResponse<String> blankKey = createTransfer(token, "", body);
        assertEquals(400, blankKey.statusCode(), "Blank Idempotency-Key must return HTTP 400");
        assertProblemCode(blankKey, "VALIDATION_ERROR");

        // The maximum accepted key length is 255 characters.
        String oversizedKey = "k".repeat(256);
        HttpResponse<String> oversized = createTransfer(token, oversizedKey, body);
        assertEquals(400, oversized.statusCode(),
                "An Idempotency-Key longer than 255 characters must return HTTP 400");

        assertProblemCode(oversized, "VALIDATION_ERROR");
    }

    @Test
    void sameKeyCannotBeReplayedByAnotherAuthenticatedOwner() throws Exception {
        String secondNationalCode = System.getenv("SECOND_SEED_NATIONAL_CODE");
        String secondPassword = System.getenv("SECOND_SEED_PASSWORD");

        Assumptions.assumeTrue(
                secondNationalCode != null && !secondNationalCode.isBlank()
                        && secondPassword != null && !secondPassword.isBlank(),
                "Configure SECOND_SEED_NATIONAL_CODE and SECOND_SEED_PASSWORD to run owner-isolation test"
        );

        String firstToken = login();
        String secondToken = login(secondNationalCode, secondPassword);
        String key = "live-idem-owner-" + UUID.randomUUID();
        String body = createTransferRequestBody("live idempotency owner isolation");

        HttpResponse<String> first = createTransfer(firstToken, key, body);
        assertCreated(first, "First owner's transfer creation must succeed");

        HttpResponse<String> otherOwnerReplay = createTransfer(secondToken, key, body);
        assertEquals(409, otherOwnerReplay.statusCode(),
                "A different authenticated owner must not replay the first owner's key");

        assertProblemCode(otherOwnerReplay, "IDEMPOTENCY_KEY_REUSED");

        HttpResponse<String> originalReplay = createTransfer(firstToken, key, body);
        assertCreated(originalReplay, "The original owner must still be able to replay the request");
        assertEquals(first.body(), originalReplay.body());
    }

    private String createReorderedRequestBody(String description) throws Exception {
        ObjectNode body = json.createObjectNode();
        body.put("description", description);
        body.put("currency", "IRR");
        body.put("amount", Long.parseLong(required("AMOUNT")));
        body.put("destination_sheba", required("DEST_SHEBA"));
        body.put("source_sheba", required("SOURCE_SHEBA"));
        return json.writeValueAsString(body);
    }

    private String createChangedRequestBody(String description) throws Exception {
        ObjectNode body = json.createObjectNode();
        body.put("source_sheba", required("SOURCE_SHEBA"));
        body.put("destination_sheba", required("DEST_SHEBA"));
        body.put("amount", Long.parseLong(required("AMOUNT")) + 1);
        body.put("currency", "IRR");
        body.put("description", description);
        return json.writeValueAsString(body);
    }
}
