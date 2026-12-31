package edu.softwarelab.starter.integration.live;

import static org.junit.jupiter.api.Assertions.*;

import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

@EnabledIfEnvironmentVariable(named = "LABBANK_LIVE_TESTS", matches = "true")
class LiveComposeIntegrationTest extends LiveIntegrationTestSupport {

    @Test
    void s1LoginReturnsUsableCustomerAccessToken() throws Exception {
        String token = login();
        assertFalse(token.isBlank(), "S1 login must return an access token");

        HttpResponse<String> me = send(
                HttpRequest.newBuilder()
                        .uri(uri(S1_BASE_URL, "/api/v1/auth/me"))
                        .timeout(Duration.ofSeconds(10))
                        .header("Authorization", "Bearer " + token)
                        .GET()
                        .build()
        );

        assertEquals(200, me.statusCode(),
                "S1 must accept the freshly issued access token"
        );

        assertFalse(json.readTree(me.body()).path("id").asText().isBlank(),
                "S1 /auth/me must return the authenticated customer's id"
        );
    }

    @Test
    void s3CreatesTransferAndExposesItAndItsEventHistory() throws Exception {
        String token = login();
        String idempotencyKey = UUID.randomUUID().toString();
        String body = createTransferRequestBody("live integration test");
        HttpResponse<String> createResponse = createTransfer(token, idempotencyKey, body);

        assertCreated(createResponse, "S3 transfer creation must succeed");

        JsonNode created = json.readTree(createResponse.body());
        String transferId = created.path("id").asText();

        assertFalse(transferId.isBlank(),
                "S3 create response must contain the new transfer id");

        HttpResponse<String> transferResponse = getTransfer(token, transferId);

        assertEquals(200, transferResponse.statusCode(),
                "S3 must return the newly created transfer");

        JsonNode transfer = json.readTree(transferResponse.body());
        assertEquals(transferId, transfer.path("id").asText());

        assertFalse(transfer.path("status").asText().isBlank(), "Transfer must have a status");

        JsonNode events = awaitTransferEvents(token, transferId, "CREATED");

        assertTrue(containsEvent(events, "CREATED"), "New transfer event history must contain CREATED");
    }

    @Test
    void s3RejectsTransferLookupWithoutAuthentication() throws Exception {
        String unknownTransferId = UUID.randomUUID().toString();

        HttpResponse<String> response = send(
                HttpRequest.newBuilder()
                        .uri(uri(S3_BASE_URL, "/api/v1/transfers/" + unknownTransferId))
                        .timeout(Duration.ofSeconds(10))
                        .GET()
                        .build()
        );

        assertEquals(401, response.statusCode(), "S3 must reject an unauthenticated transfer lookup");
    }
}
