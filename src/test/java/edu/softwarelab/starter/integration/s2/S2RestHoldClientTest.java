package edu.softwarelab.starter.integration.s2;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.stubbing.Scenario;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class S2RestHoldClientTest {
    private static final UUID ACCOUNT_ID =
            UUID.fromString("0192a7d1-0001-7000-8000-00000000a001");
    private static final UUID TRANSFER_ID =
            UUID.fromString("0192a7e4-6b1d-7c3e-9a41-2f5d8e0b7c11");
    private static final UUID CORRELATION_ID =
            UUID.fromString("0192a7e5-3b0d-7c55-9a51-0c7e2b1d8f40");
    private static final UUID HOLD_ID =
            UUID.fromString("0192a7e5-9c40-7a12-8d33-5b6f1e2a4c77");

    private WireMockServer s2Stub;
    private S2RestHoldClient client;

    @BeforeEach
    void setUp() {
        s2Stub = new WireMockServer(0);
        s2Stub.start();
        client = new S2RestHoldClient(s2Stub.baseUrl(), 500, 1_000, 3, 900, "test-token");
    }

    @AfterEach
    void tearDown() {
        if (s2Stub != null) s2Stub.stop();
    }

    @Test
    void acceptsPlatformLedgerDnsOverHttpAndEnforcesOverrideElsewhere() {
        assertDoesNotThrow(() -> new S2RestHoldClient(
                org.springframework.web.client.RestClient.builder(),
                "http://ledger:8082", 500, 1_000, 3, 900, "test-token", false));
        assertDoesNotThrow(() -> new S2RestHoldClient(
                org.springframework.web.client.RestClient.builder(),
                "http://host.docker.internal:8082", 500, 1_000, 3, 900, "test-token", false));
        assertThrows(IllegalArgumentException.class, () -> new S2RestHoldClient(
                org.springframework.web.client.RestClient.builder(),
                "http://ledger:9999", 500, 1_000, 3, 900, "test-token", false));
        assertThrows(IllegalArgumentException.class, () -> new S2RestHoldClient(
                org.springframework.web.client.RestClient.builder(),
                "http://ledger.example.test:8082", 500, 1_000, 3, 900, "test-token", false));
        assertDoesNotThrow(() -> new S2RestHoldClient(
                org.springframework.web.client.RestClient.builder(),
                "http://ledger.example.test:8082", 500, 1_000, 3, 900, "test-token", true));
    }

    @Test
    void createsHoldUsingTheDocumentedBodyAndStableHeaders() {
        s2Stub.stubFor(post(urlEqualTo(S2RestHoldClient.HOLD_PATH))
                .willReturn(aResponse().withStatus(201)
                        .withHeader("Content-Type", "application/json")
                        .withBody(successResponse())));

        var result = client.createHold(ACCOUNT_ID, 2_500_000L, "IRR",
                TRANSFER_ID, CORRELATION_ID);

        assertEquals(HOLD_ID, result.holdId());
        assertEquals("ACTIVE", result.status());
        assertEquals(2_500_000L, result.amount().amount());
        assertEquals("IRR", result.amount().currency());
        s2Stub.verify(postRequestedFor(urlEqualTo(S2RestHoldClient.HOLD_PATH))
                .withHeader("Authorization", equalTo("Bearer test-token"))
                .withHeader("Idempotency-Key", equalTo(TRANSFER_ID + ":hold"))
                .withHeader("X-Correlation-ID", equalTo(CORRELATION_ID.toString()))
                .withHeader("Content-Type", containing("application/json"))
                .withRequestBody(equalToJson("""
                        {
                          "account_id": "%s",
                          "amount": {"amount": 2500000, "currency": "IRR"},
                          "transfer_id": "%s",
                          "expires_in_seconds": 900
                        }
                        """.formatted(ACCOUNT_ID, TRANSFER_ID))));
    }

    @Test
    void retriesTransientServerFailureWithExactlyTheSameIdempotencyKeyAndPayload() {
        s2Stub.stubFor(post(urlEqualTo(S2RestHoldClient.HOLD_PATH))
                .inScenario("s2-hold-retry")
                .whenScenarioStateIs(Scenario.STARTED)
                .willReturn(aResponse().withStatus(500))
                .willSetStateTo("recovered"));
        s2Stub.stubFor(post(urlEqualTo(S2RestHoldClient.HOLD_PATH))
                .inScenario("s2-hold-retry")
                .whenScenarioStateIs("recovered")
                .willReturn(aResponse().withStatus(201)
                        .withHeader("Content-Type", "application/json")
                        .withBody(successResponse())));

        var result = client.createHold(ACCOUNT_ID, 2_500_000L, "IRR",
                TRANSFER_ID, CORRELATION_ID);

        assertEquals(HOLD_ID, result.holdId());
        s2Stub.verify(2, postRequestedFor(urlEqualTo(S2RestHoldClient.HOLD_PATH))
                .withHeader("Authorization", equalTo("Bearer test-token"))
                .withHeader("Idempotency-Key", equalTo(TRANSFER_ID + ":hold"))
                .withHeader("X-Correlation-ID", equalTo(CORRELATION_ID.toString())));
        var requests = s2Stub.findAll(postRequestedFor(urlEqualTo(S2RestHoldClient.HOLD_PATH)));
        assertEquals(requests.get(0).getBodyAsString(), requests.get(1).getBodyAsString());
    }

    @Test
    void refusesToCallS2WithoutAConfiguredServiceToken() {
        S2RestHoldClient unauthenticated = new S2RestHoldClient(
                s2Stub.baseUrl(), 500, 1_000, 1, 900, "");
        assertThrows(S2RestHoldClient.S2HoldAuthenticationException.class,
                () -> unauthenticated.createHold(ACCOUNT_ID, 2_500_000L, "IRR",
                        TRANSFER_ID, CORRELATION_ID));
        s2Stub.verify(0, postRequestedFor(urlEqualTo(S2RestHoldClient.HOLD_PATH)));
    }

    @Test
    void missingS2EndpointDisablesOnlyHoldOperations() {
        S2RestHoldClient unconfigured = new S2RestHoldClient(
                "", 500, 1_000, 1, 900, "test-token");

        S2RestHoldClient.S2HoldAuthenticationException error = assertThrows(
                S2RestHoldClient.S2HoldAuthenticationException.class,
                () -> unconfigured.createHold(ACCOUNT_ID, 2_500_000L, "IRR",
                        TRANSFER_ID, CORRELATION_ID));

        assertEquals(503, error.httpStatus());
        s2Stub.verify(0, postRequestedFor(urlEqualTo(S2RestHoldClient.HOLD_PATH)));
    }
    @Test
    void refusesToSendServiceCredentialsOverNonLoopbackHttp() {
        assertThrows(IllegalArgumentException.class,
                () -> new S2RestHoldClient("http://s2.internal:8082",
                        500, 1_000, 1, 900, "test-token"));
    }

    @Test
    void doesNotFollowRedirectsWithTheServiceBearerCredential() {
        WireMockServer redirectTarget = new WireMockServer(0);
        redirectTarget.start();
        try {
            s2Stub.stubFor(post(urlEqualTo(S2RestHoldClient.HOLD_PATH))
                    .willReturn(aResponse().withStatus(307)
                            .withHeader("Location", redirectTarget.baseUrl() + S2RestHoldClient.HOLD_PATH)));
            redirectTarget.stubFor(post(urlEqualTo(S2RestHoldClient.HOLD_PATH))
                    .willReturn(aResponse().withStatus(201)
                            .withHeader("Content-Type", "application/json")
                            .withBody(successResponse())));

            assertThrows(S2RestHoldClient.S2HoldOutcomeUnknownException.class,
                    () -> client.createHold(ACCOUNT_ID, 2_500_000L, "IRR", TRANSFER_ID, CORRELATION_ID));

            s2Stub.verify(1, postRequestedFor(urlEqualTo(S2RestHoldClient.HOLD_PATH))
                    .withHeader("Authorization", equalTo("Bearer test-token")));
            redirectTarget.verify(0, postRequestedFor(urlEqualTo(S2RestHoldClient.HOLD_PATH)));
        } finally {
            redirectTarget.stop();
        }
    }

    @Test
    void rejectsWhitespacePaddedServiceTokensAndUnsafeBaseUrlPaths() {
        assertThrows(IllegalArgumentException.class,
                () -> new S2RestHoldClient(s2Stub.baseUrl(), 500, 1_000, 1, 900, " test-token "));
        assertThrows(IllegalArgumentException.class,
                () -> new S2RestHoldClient(s2Stub.baseUrl() + "/prefix", 500, 1_000, 1, 900, "test-token"));
    }

    @Test
    void treatsOnlyOwnerConfirmedInsufficientFundsAsDefinitiveRejection() {
        s2Stub.stubFor(post(urlEqualTo(S2RestHoldClient.HOLD_PATH))
                .willReturn(aResponse().withStatus(422)
                        .withHeader("Content-Type", "application/problem+json")
                        .withBody("{\"status\":422,\"code\":\"INSUFFICIENT_FUNDS\"}")));

        var error = assertThrows(S2RestHoldClient.S2HoldRejectedException.class,
                () -> client.createHold(ACCOUNT_ID, 2_500_000L, "IRR",
                        TRANSFER_ID, CORRELATION_ID));

        assertEquals(422, error.httpStatus());
        s2Stub.verify(1, postRequestedFor(urlEqualTo(S2RestHoldClient.HOLD_PATH)));
    }

    @Test
    void treatsUnconfirmedClientErrorsAsUnknown() {
        s2Stub.stubFor(post(urlEqualTo(S2RestHoldClient.HOLD_PATH))
                .willReturn(aResponse().withStatus(400)
                        .withHeader("Content-Type", "application/problem+json")
                        .withBody("{\"status\":400,\"code\":\"VALIDATION_ERROR\"}")));

        assertThrows(S2RestHoldClient.S2HoldOutcomeUnknownException.class,
                () -> client.createHold(ACCOUNT_ID, 2_500_000L, "IRR",
                        TRANSFER_ID, CORRELATION_ID));

        s2Stub.verify(1, postRequestedFor(urlEqualTo(S2RestHoldClient.HOLD_PATH)));
    }

    @Test
    void treatsAccountBlockedAsUnknownUntilS2ConfirmsItsNoEffectSemantics() {
        s2Stub.stubFor(post(urlEqualTo(S2RestHoldClient.HOLD_PATH))
                .willReturn(aResponse().withStatus(422)
                        .withHeader("Content-Type", "application/problem+json")
                        .withBody("{\"status\":422,\"code\":\"ACCOUNT_BLOCKED\"}")));

        assertThrows(S2RestHoldClient.S2HoldOutcomeUnknownException.class,
                () -> client.createHold(ACCOUNT_ID, 2_500_000L, "IRR",
                        TRANSFER_ID, CORRELATION_ID));

        s2Stub.verify(1, postRequestedFor(urlEqualTo(S2RestHoldClient.HOLD_PATH)));
    }

    @Test
    void exhaustedServerFailuresRemainUnknownInsteadOfBecomingAConfirmedFailure() {
        s2Stub.stubFor(post(urlEqualTo(S2RestHoldClient.HOLD_PATH))
                .willReturn(aResponse().withStatus(503)));

        assertThrows(S2RestHoldClient.S2HoldOutcomeUnknownException.class,
                () -> client.createHold(ACCOUNT_ID, 2_500_000L, "IRR",
                        TRANSFER_ID, CORRELATION_ID));

        s2Stub.verify(3, postRequestedFor(urlEqualTo(S2RestHoldClient.HOLD_PATH))
                .withHeader("Idempotency-Key", equalTo(TRANSFER_ID + ":hold")));
    }

    @Test
    void refusesToTreatAnIncompleteOrMismatched201AsAConfirmedHold() {
        s2Stub.stubFor(post(urlEqualTo(S2RestHoldClient.HOLD_PATH))
                .willReturn(aResponse().withStatus(201)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "hold_id": "%s",
                                  "status": "ACTIVE",
                                  "amount": {"amount": 2500001, "currency": "IRR"},
                                  "expires_at": "2026-12-07T10:15:00Z"
                                }
                                """.formatted(HOLD_ID))));

        assertThrows(S2RestHoldClient.S2HoldOutcomeUnknownException.class,
                () -> client.createHold(ACCOUNT_ID, 2_500_000L, "IRR",
                        TRANSFER_ID, CORRELATION_ID));
    }

    @Test
    void rejectsProviderHoldWhoseExpiryIsShorterThanThePersistedRequest() {
        S2RestHoldClient longHoldClient = new S2RestHoldClient(
                s2Stub.baseUrl(), 500, 1_000, 1, 10_800, "test-token");
        s2Stub.stubFor(post(urlEqualTo(S2RestHoldClient.HOLD_PATH))
                .willReturn(aResponse().withStatus(201)
                        .withHeader("Content-Type", "application/json")
                        // This fixture is only 900 seconds long, while the
                        // persisted request requires 10,800 seconds.
                        .withBody(successResponse())));

        assertThrows(S2RestHoldClient.S2HoldOutcomeUnknownException.class,
                () -> longHoldClient.createHold(ACCOUNT_ID, 2_500_000L, "IRR",
                        TRANSFER_ID, CORRELATION_ID));

        s2Stub.verify(1, postRequestedFor(urlEqualTo(S2RestHoldClient.HOLD_PATH))
                .withRequestBody(matchingJsonPath("$.expires_in_seconds", equalTo("10800"))));
    }

    @Test
    void rejectsHoldResponseForAnotherSourceAccount() {
        UUID otherAccountId = UUID.randomUUID();
        s2Stub.stubFor(post(urlEqualTo(S2RestHoldClient.HOLD_PATH))
                .willReturn(aResponse().withStatus(201)
                        .withHeader("Content-Type", "application/json")
                        .withBody(successResponse(otherAccountId, TRANSFER_ID))));

        assertThrows(S2RestHoldClient.S2HoldOutcomeUnknownException.class,
                () -> client.createHold(ACCOUNT_ID, 2_500_000L, "IRR",
                        TRANSFER_ID, CORRELATION_ID));
    }

    @Test
    void rejectsHoldResponseForAnotherTransfer() {
        UUID otherTransferId = UUID.randomUUID();
        s2Stub.stubFor(post(urlEqualTo(S2RestHoldClient.HOLD_PATH))
                .willReturn(aResponse().withStatus(201)
                        .withHeader("Content-Type", "application/json")
                        .withBody(successResponse(ACCOUNT_ID, otherTransferId))));

        assertThrows(S2RestHoldClient.S2HoldOutcomeUnknownException.class,
                () -> client.createHold(ACCOUNT_ID, 2_500_000L, "IRR",
                        TRANSFER_ID, CORRELATION_ID));
    }

    @Test
    void rejectsHoldCommandWhenPersistedBodyIdentityDiffersFromItsMetadata() {
        S2RestHoldClient.HoldCommand tampered = new S2RestHoldClient.HoldCommand(
                TRANSFER_ID + ":hold",
                "{\"account_id\":\"" + UUID.randomUUID()
                        + "\",\"amount\":{\"amount\":2500000,\"currency\":\"IRR\"},"
                        + "\"transfer_id\":\"" + TRANSFER_ID + "\",\"expires_in_seconds\":900}",
                2_500_000L, ACCOUNT_ID, TRANSFER_ID);

        assertThrows(IllegalArgumentException.class, () -> client.createHold(tampered, CORRELATION_ID));
        s2Stub.verify(0, postRequestedFor(urlEqualTo(S2RestHoldClient.HOLD_PATH)));
    }

    @Test
    void validatesRequiredIdsAmountAndCurrencyBeforeCallingS2() {
        assertThrows(IllegalArgumentException.class,
                () -> client.createHold(null, 2_500_000L, "IRR", TRANSFER_ID, CORRELATION_ID));
        assertThrows(IllegalArgumentException.class,
                () -> client.createHold(ACCOUNT_ID, 0, "IRR", TRANSFER_ID, CORRELATION_ID));
        assertThrows(IllegalArgumentException.class,
                () -> client.createHold(ACCOUNT_ID, 2_500_000L, "USD", TRANSFER_ID, CORRELATION_ID));
        assertThrows(IllegalArgumentException.class,
                () -> client.createHold(ACCOUNT_ID, 2_500_000L, "IRR", TRANSFER_ID, null));
        s2Stub.verify(0, postRequestedFor(urlEqualTo(S2RestHoldClient.HOLD_PATH)));
    }


    @Test
    void concurrentRetriesForOneTransferReuseTheSameIdempotencyIdentityAndPayload()
            throws Exception {
        s2Stub.stubFor(post(urlEqualTo(S2RestHoldClient.HOLD_PATH))
                .willReturn(aResponse().withStatus(201)
                        .withHeader("Content-Type", "application/json")
                        .withBody(successResponse())));

        ExecutorService workers = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Future<S2RestHoldClient.HoldResponse> first = workers.submit(() -> {
                ready.countDown();
                if (!start.await(5, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Timed out waiting for concurrent Hold start");
                }
                return client.createHold(ACCOUNT_ID, 2_500_000L, "IRR",
                        TRANSFER_ID, CORRELATION_ID);
            });
            Future<S2RestHoldClient.HoldResponse> second = workers.submit(() -> {
                ready.countDown();
                if (!start.await(5, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Timed out waiting for concurrent Hold start");
                }
                return client.createHold(ACCOUNT_ID, 2_500_000L, "IRR",
                        TRANSFER_ID, CORRELATION_ID);
            });

            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();

            assertEquals(HOLD_ID, first.get(5, TimeUnit.SECONDS).holdId());
            assertEquals(HOLD_ID, second.get(5, TimeUnit.SECONDS).holdId());
            s2Stub.verify(2, postRequestedFor(urlEqualTo(S2RestHoldClient.HOLD_PATH))
                    .withHeader("Authorization", equalTo("Bearer test-token"))
                    .withHeader("Idempotency-Key", equalTo(TRANSFER_ID + ":hold"))
                    .withHeader("X-Correlation-ID", equalTo(CORRELATION_ID.toString())));

            var requests = s2Stub.findAll(postRequestedFor(urlEqualTo(S2RestHoldClient.HOLD_PATH)));
            assertEquals(requests.get(0).getBodyAsString(), requests.get(1).getBodyAsString(),
                    "concurrent attempts for one transfer must carry an identical Hold payload");
        } finally {
            start.countDown();
            workers.shutdownNow();
            assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    private static String successResponse() {
        return successResponse(ACCOUNT_ID, TRANSFER_ID);
    }

    private static String successResponse(UUID accountId, UUID transferId) {
        return """
                {
                  "hold_id": "%s",
                  "account_id": "%s",
                  "amount": {"amount": 2500000, "currency": "IRR"},
                  "status": "ACTIVE",
                  "transfer_id": "%s",
                  "expires_at": "2026-12-14T20:00:00Z",
                  "capture_entry_id": null,
                  "created_at": "2026-12-14T19:45:00Z",
                  "resolved_at": null
                }
                """.formatted(HOLD_ID, accountId, transferId);
    }
}
