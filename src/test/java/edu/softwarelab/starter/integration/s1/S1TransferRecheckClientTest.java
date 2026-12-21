package edu.softwarelab.starter.integration.s1;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static org.junit.jupiter.api.Assertions.*;

import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.stubbing.Scenario;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

import edu.softwarelab.starter.domain.Transfer;
import edu.softwarelab.starter.domain.TransferStatus;

class S1TransferRecheckClientTest {
    private static final UUID TRANSFER_ID =
            UUID.fromString("0192f5a0-7c1e-7d3a-9b2f-3c4d5e6f7a8b");
    private static final UUID OWNER_ID =
            UUID.fromString("0192f5a0-5555-7aaa-8bbb-0123456789ab");
    private static final UUID SOURCE_ID =
            UUID.fromString("0192f5a0-5555-7aaa-8bbb-0123456789ac");
    private static final UUID DESTINATION_ID =
            UUID.fromString("0192f5a0-6666-7ccc-8ddd-0123456789ab");
    private static final String CORRELATION_ID = "f18c2e22-80c8-4e1f-bc73-1ccfc21d1c9f";
    private WireMockServer s1;
    private S1ServiceTokenClient tokenClient;
    private S1TransferRecheckClient client;

    @BeforeEach
    void setUp() {
        s1 = new WireMockServer(0);
        s1.start();
        tokenClient = new S1ServiceTokenClient(RestClient.builder(), s1.baseUrl(),
                "s3-payment-service", "s3-service-secret-0123456789abcdef",
                true, 500, 1000, Clock.systemUTC());
        client = new S1TransferRecheckClient(
                RestClient.builder(), tokenClient, s1.baseUrl(), true, 500, 1000);
        stubToken("s1-service-token-1");
    }

    @AfterEach
    void tearDown() {
        if (s1 != null) s1.stop();
    }

    @Test
    void sendsPersistedOwnerAndAccountFactsUsingOnlyS1ServiceCredential() {
        stubRecheck(200, internalEligibleResponse());

        var response = client.recheck(internalTransfer(), CORRELATION_ID);

        assertEquals(TRANSFER_ID, response.transaction_id());
        assertTrue(response.eligible());
        s1.verify(1, postRequestedFor(urlEqualTo("/api/v1/accounts/transfer-recheck"))
                .withHeader("Authorization", equalTo("Bearer s1-service-token-1"))
                .withHeader("X-Correlation-ID", equalTo(CORRELATION_ID))
                .withRequestBody(matchingJsonPath("$.transaction_id", equalTo(TRANSFER_ID.toString())))
                .withRequestBody(matchingJsonPath("$.owner_id", equalTo(OWNER_ID.toString())))
                .withRequestBody(matchingJsonPath("$.source_account_id", equalTo(SOURCE_ID.toString())))
                .withRequestBody(matchingJsonPath("$.destination_account_id", equalTo(DESTINATION_ID.toString())))
                .withRequestBody(matchingJsonPath("$.amount", equalTo("250000"))));
        s1.verify(1, postRequestedFor(urlEqualTo("/api/v1/auth/service-token"))
                .withBasicAuth(new com.github.tomakehurst.wiremock.client.BasicCredentials(
                        "s3-payment-service", "s3-service-secret-0123456789abcdef")));
    }

    @Test
    void refreshesServiceTokenOnceWhenS1RejectsAnExpiredAccessToken() {
        s1.resetAll();
        s1.stubFor(post(urlEqualTo("/api/v1/auth/service-token"))
                .inScenario("token-rotation")
                .whenScenarioStateIs(Scenario.STARTED)
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody(tokenResponse("expired-service-token")))
                .willSetStateTo("REFRESHED"));
        s1.stubFor(post(urlEqualTo("/api/v1/auth/service-token"))
                .inScenario("token-rotation")
                .whenScenarioStateIs("REFRESHED")
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody(tokenResponse("fresh-service-token"))));
        s1.stubFor(post(urlEqualTo("/api/v1/accounts/transfer-recheck"))
                .inScenario("resource-token")
                .whenScenarioStateIs(Scenario.STARTED)
                .withHeader("Authorization", equalTo("Bearer expired-service-token"))
                .willReturn(aResponse().withStatus(401))
                .willSetStateTo("RETRIED"));
        s1.stubFor(post(urlEqualTo("/api/v1/accounts/transfer-recheck"))
                .inScenario("resource-token")
                .whenScenarioStateIs("RETRIED")
                .withHeader("Authorization", equalTo("Bearer fresh-service-token"))
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody(internalEligibleResponse())));

        var response = client.recheck(internalTransfer(), CORRELATION_ID);

        assertTrue(response.eligible());
        s1.verify(2, postRequestedFor(urlEqualTo("/api/v1/auth/service-token")));
        s1.verify(1, postRequestedFor(urlEqualTo("/api/v1/accounts/transfer-recheck"))
                .withHeader("Authorization", equalTo("Bearer expired-service-token")));
        s1.verify(1, postRequestedFor(urlEqualTo("/api/v1/accounts/transfer-recheck"))
                .withHeader("Authorization", equalTo("Bearer fresh-service-token")));
    }

    @Test
    void failsClosedWhenS1ReturnsAnUpstreamError() {
        stubRecheck(503, "{}");

        assertThrows(S1TransferRecheckClient.ServiceUnavailableException.class,
                () -> client.recheck(internalTransfer(), CORRELATION_ID));
    }

    @Test
    void doesNotFollowRedirectFromS1TransferRecheckEndpoint() {
        s1.stubFor(post(urlEqualTo("/api/v1/accounts/transfer-recheck"))
                .willReturn(aResponse().withStatus(302)
                        .withHeader("Location", "/credential-capture")));

        assertThrows(S1TransferRecheckClient.ServiceUnavailableException.class,
                () -> client.recheck(internalTransfer(), CORRELATION_ID));
        s1.verify(0, postRequestedFor(urlEqualTo("/credential-capture")));
        s1.verify(0, getRequestedFor(urlEqualTo("/credential-capture")));
        s1.verify(1, postRequestedFor(urlEqualTo("/api/v1/accounts/transfer-recheck")));
    }

    @Test
    void rejectsNonLocalHttpRecheckEndpointDuringConstruction() {
        assertThrows(IllegalArgumentException.class, () -> new S1TransferRecheckClient(
                RestClient.builder(), tokenClient, "http://s1.internal:8081", true, 500, 1000));
    }

    @Test
    void acceptsInternalComposeHttpUrlWhenRecheckIsDisabled() {
        assertDoesNotThrow(() -> new S1TransferRecheckClient(
                RestClient.builder(), tokenClient, "http://account:8081", false, 500, 1000));
    }
    @Test
    void acceptsTheExactInternalComposeAccountEndpointWhenRecheckIsEnabled() {
        S1ServiceTokenClient internalTokenClient = new S1ServiceTokenClient(
                RestClient.builder(), "http://account:8081",
                "s3-payment-service", "s3-service-secret-0123456789abcdef",
                true, 500, 1000, Clock.systemUTC());

        assertDoesNotThrow(() -> new S1TransferRecheckClient(
                RestClient.builder(), internalTokenClient, "http://account:8081", true, 500, 1000));
        assertThrows(IllegalArgumentException.class, () -> new S1TransferRecheckClient(
                RestClient.builder(), internalTokenClient, "http://account:8082", true, 500, 1000));
    }

    @Test
    void refusesToBuildRecheckRequestWithoutPersistedOwnerOrAccountIdentity() {
        Transfer transfer = new Transfer(
                TRANSFER_ID, "001200456789", "001200987654", null,
                SOURCE_ID, DESTINATION_ID, 250000L, "IRR", TransferStatus.RISK_MANUAL_REVIEW,
                true, "test", "idem-test", UUID.fromString(CORRELATION_ID),
                "a".repeat(64), "REVIEW", null, null, OffsetDateTime.now(ZoneOffset.UTC).minusMinutes(1),
                OffsetDateTime.now(ZoneOffset.UTC), 4L, null,
                UUID.randomUUID(), "MANUAL_REVIEW",
                OffsetDateTime.now(ZoneOffset.UTC).plusHours(1), null);

        assertThrows(S1ServiceTokenClient.ConfigurationException.class,
                () -> client.recheck(transfer, CORRELATION_ID));
    }

    private static Transfer internalTransfer() {
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        return new Transfer(
                TRANSFER_ID, "001200456789", "001200987654", null,
                SOURCE_ID, DESTINATION_ID, 250000L, "IRR", TransferStatus.RISK_MANUAL_REVIEW,
                true, "reviewed transfer", "idem-test", UUID.fromString(CORRELATION_ID),
                "a".repeat(64), "REVIEW", null, null, now.minusMinutes(1),
                now, 4L, OWNER_ID, UUID.randomUUID(),
                "MANUAL_REVIEW", now.plusHours(1), null);
    }

    private static String internalEligibleResponse() {
        return """
                {
                  "transaction_id":"%s",
                  "eligible":true,
                  "reason_code":"OK",
                  "checked_at":"%s",
                  "source":{
                    "account_id":"%s",
                    "owner_id":"%s",
                    "active":true,
                    "owner_active":true,
                    "limit":{"amount":50000000,"currency":"IRR"}
                  },
                  "destination":{
                    "found":true,
                    "account_id":"%s",
                    "active":true,
                    "owner_active":true
                  }
                }
                """.formatted(TRANSFER_ID, OffsetDateTime.now(ZoneOffset.UTC),
                SOURCE_ID, OWNER_ID, DESTINATION_ID);
    }

    private void stubToken(String token) {
        s1.stubFor(post(urlEqualTo("/api/v1/auth/service-token"))
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody(tokenResponse(token))));
    }

    private static String tokenResponse(String token) {
        return """
                {"access_token":"%s","token_type":"Bearer","expires_in":300,
                 "scope":"accounts.transfer:recheck"}
                """.formatted(token);
    }

    private void stubRecheck(int status, String body) {
        s1.stubFor(post(urlEqualTo("/api/v1/accounts/transfer-recheck"))
                .willReturn(aResponse().withStatus(status)
                        .withHeader("Content-Type", "application/json").withBody(body)));
    }
}
