package edu.softwarelab.starter.integration.live;

import static org.junit.jupiter.api.Assertions.*;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

abstract class LiveIntegrationTestSupport {
    protected static final String S1_BASE_URL =
            env("S1_BASE_URL", "http://localhost:8081");

    protected static final String S3_BASE_URL =
            env("S3_BASE_URL", "http://localhost:8083");

    protected final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    protected final ObjectMapper json = new ObjectMapper();

    protected String login() throws Exception {
        return login(required("SEED_NATIONAL_CODE"), required("SEED_PASSWORD"));
    }

    protected String login(String nationalCode, String password) throws Exception {
        ObjectNode body = json.createObjectNode();
        body.put("national_code", nationalCode);
        body.put("password", password);

        HttpRequest request = HttpRequest.newBuilder()
                .uri(uri(S1_BASE_URL, "/api/v1/auth/login"))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(
                        json.writeValueAsString(body),
                        StandardCharsets.UTF_8))
                .build();

        HttpResponse<String> response = send(request);

        assertEquals(200, response.statusCode(),
                "S1 login failed: HTTP " + response.statusCode() + " - " + response.body()
        );

        String token = json.readTree(response.body()).path("access_token").asText();
        assertFalse(token.isBlank(), "S1 login response must contain access_token");
        return token;
    }

    protected ObjectNode createTransferRequest(String description) {
        ObjectNode body = json.createObjectNode();

        body.put("source_sheba", required("SOURCE_SHEBA"));
        body.put("destination_sheba", required("DEST_SHEBA"));
        body.put("amount", Long.parseLong(required("AMOUNT")));
        body.put("currency", "IRR");
        body.put("description", description);

        return body;
    }

    protected String createTransferRequestBody(String description) throws Exception {
        return json.writeValueAsString(createTransferRequest(description));
    }

    protected HttpResponse<String> createTransfer(String token, String idempotencyKey, String body)
            throws Exception {

        HttpRequest request = HttpRequest.newBuilder()
                .uri(uri(S3_BASE_URL, "/api/v1/transfers"))
                .timeout(Duration.ofSeconds(20))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + token)
                .header("Idempotency-Key", idempotencyKey)
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();

        return send(request);
    }

    protected HttpResponse<String> getTransfer(String token, String transferId)
            throws Exception {

        HttpRequest request = HttpRequest.newBuilder()
                .uri(uri(S3_BASE_URL, "/api/v1/transfers/" + transferId))
                .timeout(Duration.ofSeconds(10))
                .header("Authorization", "Bearer " + token)
                .GET()
                .build();

        return send(request);
    }

    protected HttpResponse<String> getTransferEvents(String token, String transferId)
            throws Exception {

        HttpRequest request = HttpRequest.newBuilder()
                .uri(uri(S3_BASE_URL, "/api/v1/transfers/" + transferId + "/events"))
                .timeout(Duration.ofSeconds(10))
                .header("Authorization", "Bearer " + token)
                .GET()
                .build();

        return send(request);
    }

    protected JsonNode awaitTransferEvents(String token, String transferId, String expectedEvent)
            throws Exception {

        JsonNode events = null;
        for (int attempt = 0; attempt < 10; attempt++) {
            HttpResponse<String> response = getTransferEvents(token, transferId);

            assertEquals(200, response.statusCode(),
                    "Transfer event-history request failed: " + response.body()
            );

            events = json.readTree(response.body()).path("data");
            assertTrue(events.isArray(), "Event response must contain a data array");

            if (containsEvent(events, expectedEvent))
                return events;

            if (attempt < 9)
                Thread.sleep(300);
        }

        fail("Expected event " + expectedEvent
                + " was not found for transfer " + transferId
                + ". Last response: "
                + (events == null ? "null" : events.toPrettyString()));

        return events;
    }

    protected void assertCreated(HttpResponse<String> response, String message) {
        assertEquals(201, response.statusCode(),
                message + ": HTTP " + response.statusCode() + " - " + response.body()
        );
    }

    protected void assertProblemCode(HttpResponse<String> response, String expectedCode)
            throws Exception {

        assertTrue(response.headers()
                        .firstValue("Content-Type")
                        .orElse("")
                        .contains("application/problem+json"),
                "Error response must use application/problem+json"
        );

        JsonNode problem = json.readTree(response.body());

        assertEquals(expectedCode,
                problem.path("code").asText(),
                "Unexpected Problem Details error code: " + response.body()
        );
    }

    protected HttpResponse<String> send(HttpRequest request) throws Exception {
        return http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    protected static URI uri(String base, String path) {
        return URI.create(base.replaceAll("/+$", "") + path);
    }

    protected static boolean containsEvent(JsonNode events, String expected) {
        for (JsonNode event : events)
            if (expected.equals(event.path("eventType").asText()))
                return true;
        return false;
    }

    protected static String env(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank()
                ? fallback
                : value.trim();
    }

    protected static String required(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank())
            throw new IllegalStateException("Missing live-test environment variable: " + name);

        return value.trim();
    }
}
