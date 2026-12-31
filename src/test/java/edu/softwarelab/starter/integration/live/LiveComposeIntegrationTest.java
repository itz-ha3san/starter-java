package edu.softwarelab.starter.integration.live;

import static org.junit.jupiter.api.Assertions.*;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/** Live integration checks against an already running LabBank Compose stack. */
@EnabledIfEnvironmentVariable(named = "LABBANK_LIVE_TESTS", matches = "true")
class LiveComposeIntegrationTest {
    private static final String S1_BASE_URL = env("S1_BASE_URL", "http://localhost:8081");
    private static final String S3_BASE_URL = env("S3_BASE_URL", "http://localhost:8083");
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void s1LoginReturnsUsableCustomerAccessToken() throws Exception {
        String token = login().path("access_token").asText();
        assertFalse(token.isBlank(), "S1 login must return an access token");
        HttpResponse<String> me = send(HttpRequest.newBuilder()
                .uri(uri(S1_BASE_URL, "/api/v1/auth/me"))
                .timeout(Duration.ofSeconds(10)).header("Authorization", "Bearer " + token).GET().build());
        assertEquals(200, me.statusCode(), "S1 must accept the freshly issued access token");
        assertFalse(json.readTree(me.body()).path("id").asText().isBlank(),
                "S1 /auth/me must return the authenticated customer's id");
    }

    @Test
    void s3CreatesTransferAndExposesItAndItsEventHistory() throws Exception {
        String token = login().path("access_token").asText();
        String idempotencyKey = UUID.randomUUID().toString();
        String body = json.writeValueAsString(createTransferRequest());

        HttpResponse<String> createResponse = send(HttpRequest.newBuilder()
                .uri(uri(S3_BASE_URL, "/api/v1/transfers"))
                .timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + token)
                .header("Idempotency-Key", idempotencyKey)
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8)).build());

        assertTrue(createResponse.statusCode() == 200 || createResponse.statusCode() == 201
                        || createResponse.statusCode() == 202,
                () -> "S3 create transfer failed: HTTP " + createResponse.statusCode() + " " + createResponse.body());

        JsonNode created = json.readTree(createResponse.body());
        String transferId = created.path("id").asText();
        assertFalse(transferId.isBlank(), "S3 create response must contain the new transfer id");

        HttpResponse<String> transferResponse = send(HttpRequest.newBuilder()
                .uri(uri(S3_BASE_URL, "/api/v1/transfers/" + transferId))
                .timeout(Duration.ofSeconds(10)).header("Authorization", "Bearer " + token).GET().build());
        assertEquals(200, transferResponse.statusCode(), "S3 must return the newly created transfer");
        JsonNode transfer = json.readTree(transferResponse.body());
        assertEquals(transferId, transfer.path("id").asText());
        assertFalse(transfer.path("status").asText().isBlank());

        HttpResponse<String> eventsResponse = send(HttpRequest.newBuilder()
                .uri(uri(S3_BASE_URL, "/api/v1/transfers/" + transferId + "/events"))
                .timeout(Duration.ofSeconds(10)).header("Authorization", "Bearer " + token).GET().build());
        assertEquals(200, eventsResponse.statusCode(), "S3 must expose event history for the new transfer");
        JsonNode events = json.readTree(eventsResponse.body()).path("data");
        assertTrue(events.isArray(), "Event response must contain a data array");

        // Event publication can be asynchronous; briefly poll the history before asserting.
        for (int attempt = 0; attempt < 10 && !containsEvent(events, "CREATED"); attempt++) {
            Thread.sleep(300);
            HttpResponse<String> retry = send(HttpRequest.newBuilder()
                    .uri(uri(S3_BASE_URL, "/api/v1/transfers/" + transferId + "/events"))
                    .timeout(Duration.ofSeconds(10)).header("Authorization", "Bearer " + token).GET().build());
            assertEquals(200, retry.statusCode(), "S3 event-history retry must succeed");
            events = json.readTree(retry.body()).path("data");
            assertTrue(events.isArray(), "Event response must contain a data array");
        }
        assertTrue(containsEvent(events, "CREATED"),
                "New transfer event history did not contain CREATED for transfer " + transferId
                        + ". Last event-history response: " + events.toPrettyString());
    }

    @Test
    void s3RejectsTransferLookupWithoutAuthentication() throws Exception {
        String unknownTransferId = UUID.randomUUID().toString();
        HttpResponse<String> response = send(HttpRequest.newBuilder()
                .uri(uri(S3_BASE_URL, "/api/v1/transfers/" + unknownTransferId))
                .timeout(Duration.ofSeconds(10)).GET().build());
        assertEquals(401, response.statusCode(), "S3 must reject an unauthenticated transfer lookup");
    }

    private ObjectNode createTransferRequest() {
        ObjectNode body = json.createObjectNode();
        body.put("source_account_number", required("SOURCE_ACCOUNT_NUMBER"));
        body.put("source_sheba", required("SOURCE_SHEBA"));
        body.put("dest_account_number", required("DEST_ACCOUNT_NUMBER"));
        body.put("destination_sheba", required("DEST_SHEBA"));
        body.put("amount", new BigDecimal(required("AMOUNT")));
        body.put("currency", "IRR");
        body.put("description", "live integration test");
        return body;
    }

    private JsonNode login() throws Exception {
        ObjectNode loginBody = json.createObjectNode();
        loginBody.put("national_code", required("SEED_NATIONAL_CODE"));
        loginBody.put("password", required("SEED_PASSWORD"));
        String body = json.writeValueAsString(loginBody);

        HttpResponse<String> response = send(HttpRequest.newBuilder()
                .uri(uri(S1_BASE_URL, "/api/v1/auth/login"))
                .timeout(Duration.ofSeconds(10)).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8)).build());

        assertEquals(200, response.statusCode(),
                "S1 login failed: HTTP " + response.statusCode() + " - " + response.body());
        return json.readTree(response.body());
    }

    private HttpResponse<String> send(HttpRequest request) throws Exception {
        return http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static URI uri(String base, String path) { return URI.create(base.replaceAll("/+$", "") + path); }

    private static boolean containsEvent(JsonNode events, String expected) {
        for (JsonNode event : events)
            if (expected.equals(event.path("eventType").asText()))
                return true;
        return false;
    }

    private static String env(String name, String fallback) {
        String value = System.getenv(name); return value == null || value.isBlank() ? fallback : value.trim();
    }

    private static String required(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) throw new IllegalStateException("Missing live-test environment variable: " + name);
        return value.trim();
    }
}
