package edu.softwarelab.starter.integration.s4;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static org.junit.jupiter.api.Assertions.*;

import java.time.OffsetDateTime;
import java.util.UUID;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.stubbing.Scenario;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

/** Consumer contract tests against the exact S4-RSK OpenAPI 1.1.0 paths and JSON field names. */
class S4RiskAssessmentClientTest {

    private static final UUID TRANSACTION_ID =
            UUID.fromString("0192f5a0-7c1e-7d3a-9b2f-3c4d5e6f7a8b");
    private static final UUID SOURCE_ID =
            UUID.fromString("0192f5a0-5555-7aaa-8bbb-0123456789ab");
    private static final UUID DESTINATION_ID =
            UUID.fromString("0192f5a0-6666-7ccc-8ddd-0123456789cd");
    private static final UUID DECISION_ID =
            UUID.fromString("0192f5a0-8a11-7b6c-8e4d-1a2b3c4d5e6f");
    private static final UUID IDEMPOTENCY_KEY =
            UUID.fromString("0192f5a0-7c1e-7d3a-9b2f-3c4d5e6f7a90");
    private static final String CORRELATION_ID = "f18c2e22-80c8-4e1f-bc73-1ccfc21d1c9f";

    private WireMockServer s4;
    private S4RiskAssessmentClient client;

    @BeforeEach
    void setUp() {
        s4 = new WireMockServer(0);
        s4.start();
        client = new S4RiskAssessmentClient(
                RestClient.builder(), s4.baseUrl(), "s3-payment", "test-password");
    }

    @AfterEach
    void tearDown() {
        if (s4 != null) s4.stop();
    }

    @Test
    void acceptsPlatformRiskDockerDnsOverHttpWithoutGlobalOverride() {
        assertDoesNotThrow(() -> new S4RiskAssessmentClient(
                RestClient.builder(), "http://risk:8084", "s3-payment", "test-password",
                500, 2_000, 3, false));
    }

    @Test
    void acceptsPlatformHostGatewayOverHttpForLocalCompose() {
        assertDoesNotThrow(() -> new S4RiskAssessmentClient(
                RestClient.builder(), "http://host.docker.internal:8084",
                "s3-payment", "test-password", 500, 2_000, 3, false));
    }

    @Test
    void rejectsPlatformRiskDockerDnsOnUnexpectedPort() {
        assertThrows(IllegalArgumentException.class,
                () -> new S4RiskAssessmentClient(
                        RestClient.builder(), "http://risk:8085", "s3-payment", "test-password"));
    }

    @Test
    void rejectsArbitraryNonLoopbackHttpByDefault() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> new S4RiskAssessmentClient(
                        RestClient.builder(), "http://risk.example.test:8084",
                        "s3-payment", "test-password"));
        assertTrue(error.getMessage().contains("S4 must use HTTPS outside loopback"));
    }

    @Test
    void permitsExternalHttpOnlyWhenExplicitDevelopmentOverrideIsEnabled() {
        assertDoesNotThrow(() -> new S4RiskAssessmentClient(
                RestClient.builder(), "http://risk.example.test:8084", "s3-payment", "test-password",
                500, 2_000, 3, true));
    }

    @Test
    void permitsLoopbackHttpForLocalWireMockTests() {
        assertDoesNotThrow(() -> new S4RiskAssessmentClient(
                RestClient.builder(), s4.baseUrl(), "s3-payment", "test-password"));
    }

    @Test
    void sendsExplicitContentLengthInsteadOfChunkedEncoding() {
        stubToken("access-cl", "refresh-cl");
        s4.stubFor(post(urlEqualTo("/api/v1/risk-assessments"))
                .withHeader("Content-Length", matching("[1-9][0-9]*"))
                .withHeader("Transfer-Encoding", absent())
                .willReturn(aResponse().withStatus(201)
                        .withHeader("Content-Type", "application/json")
                        .withBody(initialDecision("APPROVE"))));

        S4RiskAssessmentClient.RiskAssessment response =
                client.assess(internalRequest(), IDEMPOTENCY_KEY, CORRELATION_ID);

        assertEquals("APPROVE", response.decision());
        s4.verify(postRequestedFor(urlEqualTo("/api/v1/auth/token/"))
                .withHeader("Content-Length", matching("[1-9][0-9]*"))
                .withoutHeader("Transfer-Encoding"));
        s4.verify(postRequestedFor(urlEqualTo("/api/v1/risk-assessments"))
                .withHeader("Content-Length", matching("[1-9][0-9]*"))
                .withoutHeader("Transfer-Encoding"));
    }
    @Test
    void missingS4ConfigurationDisablesOnlyTheRiskCapability() {
        S4RiskAssessmentClient disabled =
                new S4RiskAssessmentClient(RestClient.builder(), "", "", "");

        assertFalse(disabled.isConfigured());
        assertThrows(S4RiskAssessmentClient.S4ConfigurationException.class,
                () -> disabled.assess(internalRequest(), IDEMPOTENCY_KEY, CORRELATION_ID));
    }

    @Test
    void obtainsServiceTokenAndPostsExactInternalRiskAssessmentContract() {
        stubToken("access-1", "refresh-1");
        s4.stubFor(post(urlEqualTo("/api/v1/risk-assessments"))
                .withHeader("Authorization", equalTo("Bearer access-1"))
                .withHeader("Idempotency-Key", equalTo(IDEMPOTENCY_KEY.toString()))
                .withHeader("X-Correlation-ID", equalTo(CORRELATION_ID))
                .withRequestBody(matchingJsonPath("$.transaction_id", equalTo(TRANSACTION_ID.toString())))
                .withRequestBody(matchingJsonPath("$.transfer_type", equalTo("INTERNAL")))
                .withRequestBody(matchingJsonPath("$.source_account_id", equalTo(SOURCE_ID.toString())))
                .withRequestBody(matchingJsonPath("$.destination_account_id", equalTo(DESTINATION_ID.toString())))
                .withRequestBody(matchingJsonPath("$.amount", equalTo("2500000")))
                .withRequestBody(matchingJsonPath("$.currency", equalTo("IRR")))
                .willReturn(aResponse().withStatus(201)
                        .withHeader("Content-Type", "application/json")
                        .withBody(initialDecision("APPROVE"))));

        S4RiskAssessmentClient.RiskAssessment result =
                client.assess(internalRequest(), IDEMPOTENCY_KEY, CORRELATION_ID);

        assertEquals(DECISION_ID, result.decisionId());
        assertEquals(TRANSACTION_ID, result.transactionId());
        assertEquals("APPROVE", result.decision());
        assertEquals("NO_RULE_MATCHED", result.reasons().get(0).code());
        s4.verify(1, postRequestedFor(urlEqualTo("/api/v1/auth/token/"))
                .withRequestBody(equalToJson("""
                        {"username":"s3-payment","password":"test-password"}
                        """)));
        s4.verify(1, postRequestedFor(urlEqualTo("/api/v1/risk-assessments")));
    }

    @Test
    void rotatesRefreshTokenAndRetriesAssessmentOnceAfterUnauthorized() {
        stubToken("access-1", "refresh-1");
        s4.stubFor(post(urlEqualTo("/api/v1/risk-assessments"))
                .inScenario("expired-access")
                .whenScenarioStateIs(Scenario.STARTED)
                .willReturn(aResponse().withStatus(401)
                        .withHeader("Content-Type", "application/problem+json")
                        .withBody("{\"status\":401,\"code\":\"UNAUTHORIZED\"}"))
                .willSetStateTo("refreshed"));
        s4.stubFor(post(urlEqualTo("/api/v1/auth/token/refresh/"))
                .withRequestBody(equalToJson("{\"refresh\":\"refresh-1\"}"))
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {"access":"access-2","refresh":"refresh-2"}
                                """)));
        s4.stubFor(post(urlEqualTo("/api/v1/risk-assessments"))
                .inScenario("expired-access")
                .whenScenarioStateIs("refreshed")
                .withHeader("Authorization", equalTo("Bearer access-2"))
                .willReturn(aResponse().withStatus(201)
                        .withHeader("Content-Type", "application/json")
                        .withBody(initialDecision("REVIEW"))));

        S4RiskAssessmentClient.RiskAssessment result =
                client.assess(internalRequest(), IDEMPOTENCY_KEY, CORRELATION_ID);

        assertEquals("REVIEW", result.decision());
        s4.verify(1, postRequestedFor(urlEqualTo("/api/v1/auth/token/refresh/")));
        s4.verify(2, postRequestedFor(urlEqualTo("/api/v1/risk-assessments")));
    }

    @Test
    void externalTransferSendsIbanAndExplicitNullAccountId() {
        stubToken("access-1", "refresh-1");
        s4.stubFor(post(urlEqualTo("/api/v1/risk-assessments"))
                .withRequestBody(matchingJsonPath("$.transfer_type", equalTo("EXTERNAL")))
                .withRequestBody(matchingJsonPath("$.destination_iban",
                        equalTo("IR760990000000100324200002")))
                .willReturn(aResponse().withStatus(201)
                        .withHeader("Content-Type", "application/json")
                        .withBody(initialDecision("REVIEW"))));

        var request = new S4RiskAssessmentClient.RiskAssessmentRequest(
                TRANSACTION_ID, "EXTERNAL", SOURCE_ID, null,
                "IR760990000000100324200002", 5_000_000L, "IRR",
                OffsetDateTime.parse("2026-12-05T10:00:00+03:30"));

        S4RiskAssessmentClient.RiskAssessment result =
                client.assess(request, IDEMPOTENCY_KEY, CORRELATION_ID);

        assertEquals("REVIEW", result.decision());
    }

    @Test
    void mapsMissingPaymentServiceRoleToForbidden() {
        stubToken("access-1", "refresh-1");
        s4.stubFor(post(urlEqualTo("/api/v1/risk-assessments"))
                .willReturn(aResponse().withStatus(403)
                        .withHeader("Content-Type", "application/problem+json")
                        .withBody("{\"status\":403,\"code\":\"FORBIDDEN\"}")));

        assertThrows(S4RiskAssessmentClient.S4ForbiddenException.class,
                () -> client.assess(internalRequest(), IDEMPOTENCY_KEY, CORRELATION_ID));
    }

    @Test
    void retriesTransientAssessmentWithTheSameIdempotencyKeyAndCorrelationId() {
        stubToken("access-1", "refresh-1");
        s4.stubFor(post(urlEqualTo("/api/v1/risk-assessments"))
                .inScenario("temporary-outage")
                .whenScenarioStateIs(Scenario.STARTED)
                .withHeader("Idempotency-Key", equalTo(IDEMPOTENCY_KEY.toString()))
                .withHeader("X-Correlation-ID", equalTo(CORRELATION_ID))
                .willReturn(aResponse().withStatus(503))
                .willSetStateTo("first-retry"));
        s4.stubFor(post(urlEqualTo("/api/v1/risk-assessments"))
                .inScenario("temporary-outage")
                .whenScenarioStateIs("first-retry")
                .withHeader("Idempotency-Key", equalTo(IDEMPOTENCY_KEY.toString()))
                .withHeader("X-Correlation-ID", equalTo(CORRELATION_ID))
                .willReturn(aResponse().withStatus(503))
                .willSetStateTo("second-retry"));
        s4.stubFor(post(urlEqualTo("/api/v1/risk-assessments"))
                .inScenario("temporary-outage")
                .whenScenarioStateIs("second-retry")
                .withHeader("Idempotency-Key", equalTo(IDEMPOTENCY_KEY.toString()))
                .withHeader("X-Correlation-ID", equalTo(CORRELATION_ID))
                .willReturn(aResponse().withStatus(201)
                        .withHeader("Content-Type", "application/json")
                        .withBody(initialDecision("APPROVE"))));

        var result = client.assess(internalRequest(), IDEMPOTENCY_KEY, CORRELATION_ID);

        assertEquals("APPROVE", result.decision());
        s4.verify(3, postRequestedFor(urlEqualTo("/api/v1/risk-assessments"))
                .withHeader("Idempotency-Key", equalTo(IDEMPOTENCY_KEY.toString()))
                .withHeader("X-Correlation-ID", equalTo(CORRELATION_ID)));
        s4.verify(1, postRequestedFor(urlEqualTo("/api/v1/auth/token/")));
    }

    @Test
    void sendsServiceKeyHeaderOnPostAndGetAssessmentsWhenConfigured() {
        String key = "s4-test-service-key-not-real";
        S4RiskAssessmentClient keyedClient = new S4RiskAssessmentClient(
                RestClient.builder(), s4.baseUrl(), "s3-payment", "test-password",
                500, 2_000, 3, false, key);
        stubToken("access-keyed", "refresh-keyed");
        s4.stubFor(post(urlEqualTo("/api/v1/risk-assessments"))
                .withHeader("X-Service-Key", equalTo(key))
                .withHeader("Authorization", equalTo("Bearer access-keyed"))
                .willReturn(aResponse().withStatus(201)
                        .withHeader("Content-Type", "application/json")
                        .withBody(initialDecision("APPROVE"))));
        s4.stubFor(get(urlEqualTo("/api/v1/risk-assessments/" + DECISION_ID))
                .withHeader("X-Service-Key", equalTo(key))
                .withHeader("Authorization", equalTo("Bearer access-keyed"))
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody(initialDecision("APPROVE"))));

        assertEquals("APPROVE", keyedClient.assess(internalRequest(), IDEMPOTENCY_KEY, CORRELATION_ID).decision());
        assertEquals("APPROVE", keyedClient.getAssessment(DECISION_ID, CORRELATION_ID).decision());

        s4.verify(1, postRequestedFor(urlEqualTo("/api/v1/auth/token/"))
                .withoutHeader("X-Service-Key"));
        s4.verify(1, postRequestedFor(urlEqualTo("/api/v1/risk-assessments"))
                .withHeader("X-Service-Key", equalTo(key)));
        s4.verify(1, getRequestedFor(urlEqualTo("/api/v1/risk-assessments/" + DECISION_ID))
                .withHeader("X-Service-Key", equalTo(key)));
    }

    @Test
    void omitsServiceKeyHeaderWhenUnconfigured() {
        stubToken("access-nokey", "refresh-nokey");
        s4.stubFor(post(urlEqualTo("/api/v1/risk-assessments"))
                .withHeader("X-Service-Key", absent())
                .willReturn(aResponse().withStatus(201)
                        .withHeader("Content-Type", "application/json")
                        .withBody(initialDecision("APPROVE"))));
        s4.stubFor(get(urlEqualTo("/api/v1/risk-assessments/" + DECISION_ID))
                .withHeader("X-Service-Key", absent())
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody(initialDecision("APPROVE"))));

        assertEquals("APPROVE", client.assess(internalRequest(), IDEMPOTENCY_KEY, CORRELATION_ID).decision());
        assertEquals("APPROVE", client.getAssessment(DECISION_ID, CORRELATION_ID).decision());

        s4.verify(1, postRequestedFor(urlEqualTo("/api/v1/risk-assessments"))
                .withoutHeader("X-Service-Key"));
        s4.verify(1, getRequestedFor(urlEqualTo("/api/v1/risk-assessments/" + DECISION_ID))
                .withoutHeader("X-Service-Key"));
    }

    @Test
    void assessmentGetNeverFollowsRedirectWithTheServiceBearerToken() {
        WireMockServer redirectTarget = new WireMockServer(0);
        redirectTarget.start();
        try {
            stubToken("access-redirect-test", "refresh-redirect-test");
            s4.stubFor(get(urlEqualTo("/api/v1/risk-assessments/" + DECISION_ID))
                    .withHeader("Authorization", equalTo("Bearer access-redirect-test"))
                    .willReturn(aResponse().withStatus(302)
                            .withHeader("Location", redirectTarget.baseUrl() + "/credential-sink")));
            redirectTarget.stubFor(get(urlEqualTo("/credential-sink"))
                    .willReturn(aResponse().withStatus(200)
                            .withHeader("Content-Type", "application/json")
                            .withBody(initialDecision("APPROVE"))));

            assertThrows(S4RiskAssessmentClient.S4UnavailableException.class,
                    () -> client.getAssessment(DECISION_ID, CORRELATION_ID));

            redirectTarget.verify(0, getRequestedFor(urlEqualTo("/credential-sink")));
            s4.verify(1, getRequestedFor(urlEqualTo("/api/v1/risk-assessments/" + DECISION_ID))
                    .withHeader("Authorization", equalTo("Bearer access-redirect-test")));
        } finally {
            redirectTarget.stop();
        }
    }

    private void stubToken(String access, String refresh) {
        s4.stubFor(post(urlEqualTo("/api/v1/auth/token/"))
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {"access":"%s","refresh":"%s"}
                                """.formatted(access, refresh))));
    }

    private static S4RiskAssessmentClient.RiskAssessmentRequest internalRequest() {
        return new S4RiskAssessmentClient.RiskAssessmentRequest(
                TRANSACTION_ID, "INTERNAL", SOURCE_ID, DESTINATION_ID, null,
                2_500_000L, "IRR", OffsetDateTime.parse("2026-12-05T10:00:00Z"));
    }

    private static String initialDecision(String decision) {
        return """
                {
                  "decision_id": "%s",
                  "transaction_id": "%s",
                  "decision": "%s",
                  "evaluated_at": "2026-12-05T10:00:01Z",
                  "reasons": [{"code":"NO_RULE_MATCHED","message":"No blocking rule matched"}]
                }
                """.formatted(DECISION_ID, TRANSACTION_ID, decision);
    }
}
