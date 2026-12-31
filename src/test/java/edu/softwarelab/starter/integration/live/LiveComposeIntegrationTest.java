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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/** Read-only checks against an already running LabBank Compose stack. */
@EnabledIfEnvironmentVariable(named = "LABBANK_LIVE_TESTS", matches = "true")
class LiveComposeIntegrationTest {
    private static final String S1_BASE_URL = env("S1_BASE_URL", "http://localhost:8081");
    private static final String S3_BASE_URL = env("S3_BASE_URL", "http://localhost:8083");
    private static final String NATIONAL_CODE = required("SEED_NATIONAL_CODE");
    private static final String PASSWORD = required("SEED_PASSWORD");
    private static final String TRANSFER_ID = required("TRANSFER_ID");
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
    void s3ReturnsExistingTransferAndItsEventHistory() throws Exception {
        String token = login().path("access_token").asText();
        HttpResponse<String> transferResponse = send(HttpRequest.newBuilder()
                .uri(uri(S3_BASE_URL, "/api/v1/transfers/" + TRANSFER_ID))
                .timeout(Duration.ofSeconds(10)).header("Authorization", "Bearer " + token).GET().build());
        assertEquals(200, transferResponse.statusCode(), "S3 must return the existing transfer to its owner");
        JsonNode transfer = json.readTree(transferResponse.body());
        assertEquals(TRANSFER_ID, transfer.path("id").asText());
        assertFalse(transfer.path("status").asText().isBlank());

        HttpResponse<String> eventsResponse = send(HttpRequest.newBuilder()
                .uri(uri(S3_BASE_URL, "/api/v1/transfers/" + TRANSFER_ID + "/events"))
                .timeout(Duration.ofSeconds(10)).header("Authorization", "Bearer " + token).GET().build());
        assertEquals(200, eventsResponse.statusCode(), "S3 must expose event history to the owner");
        JsonNode events = json.readTree(eventsResponse.body()).path("data");
        assertTrue(events.isArray(), "Event response must contain a data array");
        assertFalse(events.isEmpty(), "Existing transfer must have at least its CREATED event");
        assertTrue(containsEvent(events, "CREATED"), "Event history must contain CREATED");
    }

    @Test
    void s3RejectsTransferLookupWithoutAuthentication() throws Exception {
        HttpResponse<String> response = send(HttpRequest.newBuilder()
                .uri(uri(S3_BASE_URL, "/api/v1/transfers/" + TRANSFER_ID))
                .timeout(Duration.ofSeconds(10)).GET().build());
        assertEquals(401, response.statusCode(), "S3 must reject unauthenticated transfer lookup");
    }

    private JsonNode login() throws Exception {
        String body = json.writeValueAsString(new LoginRequest(NATIONAL_CODE, PASSWORD));
        HttpResponse<String> response = send(HttpRequest.newBuilder()
                .uri(uri(S1_BASE_URL, "/api/v1/auth/login"))
                .timeout(Duration.ofSeconds(10)).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8)).build());
        assertEquals(200, response.statusCode(), "S1 login failed; check seed credentials and readiness");
        return json.readTree(response.body());
    }

    private HttpResponse<String> send(HttpRequest request) throws Exception {
        return http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }
    private static URI uri(String base, String path) { return URI.create(base.replaceAll("/+$", "") + path); }
    private static boolean containsEvent(JsonNode events, String expected) {
        for (JsonNode event : events) if (expected.equals(event.path("event_type").asText())) return true;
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
    private record LoginRequest(String national_code, String password) { }
}