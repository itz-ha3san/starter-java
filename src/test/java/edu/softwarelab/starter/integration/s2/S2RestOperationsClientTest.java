package edu.softwarelab.starter.integration.s2;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.UUID;

import com.github.tomakehurst.wiremock.WireMockServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class S2RestOperationsClientTest {
    private static final UUID ACCOUNT_ID = UUID.fromString("0192a7d1-0001-7000-8000-00000000a001");
    private static final UUID DESTINATION_ID = UUID.fromString("0192a7d1-0002-7000-8000-00000000a002");
    private static final UUID CLEARING_ACCOUNT_ID = UUID.fromString("0192a7d1-0003-7000-8000-00000000a003");
    private static final UUID TRANSFER_ID = UUID.fromString("0192a7e4-6b1d-7c3e-9a41-2f5d8e0b7c11");
    private static final UUID CORRELATION_ID = UUID.fromString("0192a7e5-3b0d-7c55-9a51-0c7e2b1d8f40");
    private static final UUID HOLD_ID = UUID.fromString("0192a7e5-9c40-7a12-8d33-5b6f1e2a4c77");
    private static final UUID ENTRY_ID = UUID.fromString("0192a7e6-9c40-7a12-8d33-5b6f1e2a4c77");

    private WireMockServer s2Stub;
    private S2RestOperationsClient client;

    @BeforeEach
    void setUp() {
        s2Stub = new WireMockServer(0);
        s2Stub.start();
        client = new S2RestOperationsClient(s2Stub.baseUrl(), 500, 1_000, 3, "test-token");
    }

    @AfterEach
    void tearDown() {
        if (s2Stub != null) s2Stub.stop();
    }

    @Test
    void acceptsPlatformLedgerDnsOverHttpAndEnforcesOverrideElsewhere() {
        assertDoesNotThrow(() -> new S2RestOperationsClient(
                org.springframework.web.client.RestClient.builder(),
                "http://ledger:8082", 500, 1_000, 3, "test-token", false));
        assertThrows(IllegalArgumentException.class, () -> new S2RestOperationsClient(
                org.springframework.web.client.RestClient.builder(),
                "http://ledger:9999", 500, 1_000, 3, "test-token", false));
        assertThrows(IllegalArgumentException.class, () -> new S2RestOperationsClient(
                org.springframework.web.client.RestClient.builder(),
                "http://ledger.example.test:8082", 500, 1_000, 3, "test-token", false));
        assertDoesNotThrow(() -> new S2RestOperationsClient(
                org.springframework.web.client.RestClient.builder(),
                "http://ledger.example.test:8082", 500, 1_000, 3, "test-token", true));
    }

    @Test
    void getsHoldWithServiceAuthAndCorrelationHeaders() {
        s2Stub.stubFor(get(urlEqualTo(S2RestOperationsClient.HOLDS_PATH + "/" + HOLD_ID))
                .willReturn(okJson(holdResponse("ACTIVE", null))));

        var response = client.getHold(HOLD_ID, CORRELATION_ID);

        assertEquals(HOLD_ID, response.holdId());
        assertEquals(TRANSFER_ID, response.transferId());
        s2Stub.verify(getRequestedFor(urlEqualTo(S2RestOperationsClient.HOLDS_PATH + "/" + HOLD_ID))
                .withHeader("Authorization", equalTo("Bearer test-token"))
                .withHeader("X-Correlation-ID", equalTo(CORRELATION_ID.toString())));
    }

    @Test
    void missingS2EndpointDisablesOnlyLedgerOperationRequests() {
        S2RestOperationsClient unconfigured = new S2RestOperationsClient(
                "", 500, 1_000, 1, "test-token");

        S2RestOperationsClient.S2RestAuthenticationException error = assertThrows(
                S2RestOperationsClient.S2RestAuthenticationException.class,
                () -> unconfigured.getHold(HOLD_ID, CORRELATION_ID));

        assertEquals(503, error.httpStatus());
        s2Stub.verify(0, getRequestedFor(urlEqualTo(S2RestOperationsClient.HOLDS_PATH + "/" + HOLD_ID)));
    }
    @Test
    void releasesWithStableKeyAndAnOptionalEmptyBody() {
        s2Stub.stubFor(post(urlEqualTo(S2RestOperationsClient.HOLDS_PATH + "/" + HOLD_ID + "/release"))
                .willReturn(okJson(holdResponse("RELEASED", null))));
        var command = client.prepareRelease(TRANSFER_ID, HOLD_ID, null);

        var response = client.release(command, CORRELATION_ID);

        assertEquals("RELEASED", response.status());
        s2Stub.verify(postRequestedFor(urlEqualTo(S2RestOperationsClient.HOLDS_PATH + "/" + HOLD_ID + "/release"))
                .withHeader("Authorization", equalTo("Bearer test-token"))
                .withHeader("Idempotency-Key", equalTo(TRANSFER_ID + ":release"))
                .withHeader("X-Correlation-ID", equalTo(CORRELATION_ID.toString())));
        assertEquals(0, s2Stub.getAllServeEvents().get(0).getRequest().getBody().length,
                "bodyless Release must not send a JSON literal or synthetic payload");
    }

    @Test
    void releaseIncludesReasonOnlyWhenOneWasProvided() {
        s2Stub.stubFor(post(urlEqualTo(S2RestOperationsClient.HOLDS_PATH + "/" + HOLD_ID + "/release"))
                .willReturn(okJson(holdResponse("RELEASED", null))));
        var command = client.prepareRelease(TRANSFER_ID, HOLD_ID, "External settlement rejected");

        client.release(command, CORRELATION_ID);

        s2Stub.verify(postRequestedFor(urlEqualTo(S2RestOperationsClient.HOLDS_PATH + "/" + HOLD_ID + "/release"))
                .withRequestBody(equalToJson("{\"reason\":\"External settlement rejected\"}")));
    }

    @Test
    void capturesInternalTransferAndValidatesCaptureEntryId() {
        s2Stub.stubFor(post(urlEqualTo(S2RestOperationsClient.HOLDS_PATH + "/" + HOLD_ID + "/capture"))
                .willReturn(okJson(captureResponse("TRANSFER_INTERNAL", DESTINATION_ID))));
        var command = client.prepareCapture(TRANSFER_ID, HOLD_ID, true, DESTINATION_ID, "Internal transfer");

        var response = client.capture(command, CORRELATION_ID);

        assertEquals(ENTRY_ID, response.entry().entryId());
        assertEquals(ENTRY_ID, response.hold().captureEntryId());
        s2Stub.verify(postRequestedFor(urlEqualTo(S2RestOperationsClient.HOLDS_PATH + "/" + HOLD_ID + "/capture"))
                .withHeader("Idempotency-Key", equalTo(TRANSFER_ID + ":capture"))
                .withRequestBody(equalToJson("""
                        {"transfer_type":"INTERNAL","destination_account_id":"%s","description":"Internal transfer"}
                        """.formatted(DESTINATION_ID))));
    }

    @Test
    void capturesExternalTransferWithoutAConflictingDestinationAccount() {
        s2Stub.stubFor(post(urlEqualTo(S2RestOperationsClient.HOLDS_PATH + "/" + HOLD_ID + "/capture"))
                .willReturn(okJson(captureResponse("TRANSFER_EXTERNAL", null))));
        var command = client.prepareCapture(TRANSFER_ID, HOLD_ID, false, null, "External transfer");

        client.capture(command, CORRELATION_ID);

        s2Stub.verify(postRequestedFor(urlEqualTo(S2RestOperationsClient.HOLDS_PATH + "/" + HOLD_ID + "/capture"))
                .withRequestBody(equalToJson("""
                        {"transfer_type":"EXTERNAL","description":"External transfer"}
                        """)));
    }

    @Test
    void rejectsDestinationAccountOnExternalCaptureInsteadOfSilentlyDroppingIt() {
        assertThrows(IllegalArgumentException.class,
                () -> client.prepareCapture(TRANSFER_ID, HOLD_ID, false, DESTINATION_ID, "External transfer"));
        s2Stub.verify(0, postRequestedFor(urlEqualTo(S2RestOperationsClient.HOLDS_PATH + "/" + HOLD_ID + "/capture")));
    }

    @Test
    void captureResponseMustBelongToTheSameTransferAsThePersistedCommand() {
        UUID otherTransferId = UUID.randomUUID();
        s2Stub.stubFor(post(urlEqualTo(S2RestOperationsClient.HOLDS_PATH + "/" + HOLD_ID + "/capture"))
                .willReturn(okJson(captureResponse("TRANSFER_INTERNAL", DESTINATION_ID)
                        .replace(TRANSFER_ID.toString(), otherTransferId.toString()))));
        var command = client.prepareCapture(TRANSFER_ID, HOLD_ID, true, DESTINATION_ID, "Internal transfer");

        assertThrows(S2RestOperationsClient.S2RestOutcomeUnknownException.class,
                () -> client.capture(command, CORRELATION_ID));
    }

    @Test
    void unspecifiedCaptureConflictRemainsUnknownUntilInquiry() {
        s2Stub.stubFor(post(urlEqualTo(S2RestOperationsClient.HOLDS_PATH + "/" + HOLD_ID + "/capture"))
                .willReturn(aResponse().withStatus(409)
                        .withHeader("Content-Type", "application/problem+json")
                        .withBody("{\"status\":409,\"code\":\"HOLD_EXPIRED\"}")));
        var command = client.prepareCapture(TRANSFER_ID, HOLD_ID, true, DESTINATION_ID, null);

        assertThrows(S2RestOperationsClient.S2RestOutcomeUnknownException.class,
                () -> client.capture(command, CORRELATION_ID));
    }

    @Test
    void captureInsufficientFundsCodeIsNotAssumedToBeDefinitiveByTheV2Handoff() {
        s2Stub.stubFor(post(urlEqualTo(S2RestOperationsClient.HOLDS_PATH + "/" + HOLD_ID + "/capture"))
                .willReturn(aResponse().withStatus(422)
                        .withHeader("Content-Type", "application/problem+json")
                        .withBody("{\"status\":422,\"code\":\"INSUFFICIENT_FUNDS\"}")));
        var command = client.prepareCapture(TRANSFER_ID, HOLD_ID, true, DESTINATION_ID, null);

        assertThrows(S2RestOperationsClient.S2RestOutcomeUnknownException.class,
                () -> client.capture(command, CORRELATION_ID));
    }

    @Test
    void releaseReceiptMustMatchThePersistedSourceAccountAndAmount() {
        var response = new S2RestOperationsClient.HoldResponse(
                HOLD_ID, ACCOUNT_ID, new S2RestOperationsClient.Money(2_500_000L, "IRR"),
                "RELEASED", TRANSFER_ID,
                java.time.OffsetDateTime.parse("2026-12-12T12:15:00Z"), null,
                java.time.OffsetDateTime.parse("2026-12-12T12:00:00Z"),
                java.time.OffsetDateTime.parse("2026-12-12T12:01:00Z"));

        assertDoesNotThrow(() -> client.validateReleaseResponse(
                response, TRANSFER_ID, HOLD_ID, ACCOUNT_ID, 2_500_000L));
        assertThrows(S2RestOperationsClient.S2RestOutcomeUnknownException.class,
                () -> client.validateReleaseResponse(
                        response, TRANSFER_ID, HOLD_ID, DESTINATION_ID, 2_500_000L));
        assertThrows(S2RestOperationsClient.S2RestOutcomeUnknownException.class,
                () -> client.validateReleaseResponse(
                        response, TRANSFER_ID, HOLD_ID, ACCOUNT_ID, 2_500_001L));
    }

    @Test
    void captureReceiptMustMatchThePersistedSourceAccountAndAmount() {
        var response = new S2RestOperationsClient.CaptureResponse(
                new S2RestOperationsClient.HoldResponse(
                        HOLD_ID, ACCOUNT_ID, new S2RestOperationsClient.Money(2_500_000L, "IRR"),
                        "CAPTURED", TRANSFER_ID,
                        java.time.OffsetDateTime.parse("2026-12-12T12:15:00Z"), ENTRY_ID,
                        java.time.OffsetDateTime.parse("2026-12-12T12:00:00Z"),
                        java.time.OffsetDateTime.parse("2026-12-12T12:01:00Z")),
                new S2RestOperationsClient.JournalEntryResponse(
                        ENTRY_ID, 123L, "TRANSFER_INTERNAL", "TRANSFER", TRANSFER_ID,
                        "transfer", new S2RestOperationsClient.Money(2_500_000L, "IRR"),
                        java.time.OffsetDateTime.parse("2026-12-12T12:01:00Z"),
                        java.time.LocalDate.parse("2026-12-12"), null, false,
                        CORRELATION_ID.toString(), java.util.List.of(
                                new S2RestOperationsClient.JournalLineResponse(
                                        1, ACCOUNT_ID, "DEBIT", 2_500_000L, 7_500_000L),
                                new S2RestOperationsClient.JournalLineResponse(
                                        2, DESTINATION_ID, "CREDIT", 2_500_000L, 2_500_000L))));

        assertDoesNotThrow(() -> client.validateCaptureResponse(
                response, TRANSFER_ID, HOLD_ID, S2RestOperationsClient.TransferType.INTERNAL,
                CORRELATION_ID, ACCOUNT_ID, DESTINATION_ID, 2_500_000L));
        assertThrows(S2RestOperationsClient.S2RestOutcomeUnknownException.class,
                () -> client.validateCaptureResponse(
                        response, TRANSFER_ID, HOLD_ID, S2RestOperationsClient.TransferType.INTERNAL,
                        CORRELATION_ID, DESTINATION_ID, DESTINATION_ID, 2_500_000L));
        assertThrows(S2RestOperationsClient.S2RestOutcomeUnknownException.class,
                () -> client.validateCaptureResponse(
                        response, TRANSFER_ID, HOLD_ID, S2RestOperationsClient.TransferType.INTERNAL,
                        CORRELATION_ID, ACCOUNT_ID, DESTINATION_ID, 2_500_001L));
    }

    @Test
    void captureReceiptRejectsUnbalancedOrMisclassifiedJournalLines() {
        var valid = new S2RestOperationsClient.CaptureResponse(
                new S2RestOperationsClient.HoldResponse(
                        HOLD_ID, ACCOUNT_ID, new S2RestOperationsClient.Money(2_500_000L, "IRR"),
                        "CAPTURED", TRANSFER_ID,
                        java.time.OffsetDateTime.parse("2026-12-12T12:15:00Z"), ENTRY_ID,
                        java.time.OffsetDateTime.parse("2026-12-12T12:00:00Z"),
                        java.time.OffsetDateTime.parse("2026-12-12T12:01:00Z")),
                new S2RestOperationsClient.JournalEntryResponse(
                        ENTRY_ID, 123L, "TRANSFER_INTERNAL", "TRANSFER", TRANSFER_ID,
                        "transfer", new S2RestOperationsClient.Money(2_500_000L, "IRR"),
                        java.time.OffsetDateTime.parse("2026-12-12T12:01:00Z"),
                        java.time.LocalDate.parse("2026-12-12"), null, false,
                        CORRELATION_ID.toString(), java.util.List.of(
                                new S2RestOperationsClient.JournalLineResponse(
                                        1, ACCOUNT_ID, "DEBIT", 2_500_000L, 7_500_000L),
                                new S2RestOperationsClient.JournalLineResponse(
                                        2, DESTINATION_ID, "CREDIT", 2_500_000L, 2_500_000L))));

        var unbalanced = new S2RestOperationsClient.CaptureResponse(valid.hold(),
                new S2RestOperationsClient.JournalEntryResponse(
                        valid.entry().entryId(), valid.entry().entryNumber(), valid.entry().entryType(),
                        valid.entry().referenceType(), valid.entry().referenceId(), valid.entry().description(),
                        valid.entry().total(), valid.entry().postedAt(), valid.entry().businessDate(),
                        valid.entry().reversesEntryId(), valid.entry().isReversed(),
                        valid.entry().correlationId(), java.util.List.of(
                                new S2RestOperationsClient.JournalLineResponse(
                                        1, ACCOUNT_ID, "DEBIT", 2_500_000L, 7_500_000L),
                                new S2RestOperationsClient.JournalLineResponse(
                                        2, DESTINATION_ID, "CREDIT", 2_400_000L, 2_400_000L))));

        var wrongDirection = new S2RestOperationsClient.CaptureResponse(valid.hold(),
                new S2RestOperationsClient.JournalEntryResponse(
                        valid.entry().entryId(), valid.entry().entryNumber(), valid.entry().entryType(),
                        valid.entry().referenceType(), valid.entry().referenceId(), valid.entry().description(),
                        valid.entry().total(), valid.entry().postedAt(), valid.entry().businessDate(),
                        valid.entry().reversesEntryId(), valid.entry().isReversed(),
                        valid.entry().correlationId(), java.util.List.of(
                                new S2RestOperationsClient.JournalLineResponse(
                                        1, ACCOUNT_ID, "CREDIT", 2_500_000L, 7_500_000L),
                                new S2RestOperationsClient.JournalLineResponse(
                                        2, DESTINATION_ID, "CREDIT", 2_500_000L, 2_500_000L))));

        assertDoesNotThrow(() -> client.validateCaptureResponse(
                valid, TRANSFER_ID, HOLD_ID,
                S2RestOperationsClient.TransferType.INTERNAL, CORRELATION_ID));
        assertThrows(S2RestOperationsClient.S2RestOutcomeUnknownException.class,
                () -> client.validateCaptureResponse(unbalanced, TRANSFER_ID, HOLD_ID,
                        S2RestOperationsClient.TransferType.INTERNAL, CORRELATION_ID));
        assertThrows(S2RestOperationsClient.S2RestOutcomeUnknownException.class,
                () -> client.validateCaptureResponse(wrongDirection, TRANSFER_ID, HOLD_ID,
                        S2RestOperationsClient.TransferType.INTERNAL, CORRELATION_ID));
    }

    @Test
    void captureReceiptRejectsReversedOrNonCanonicalJournalEntries() {
        var hold = new S2RestOperationsClient.HoldResponse(
                HOLD_ID, ACCOUNT_ID, new S2RestOperationsClient.Money(2_500_000L, "IRR"),
                "CAPTURED", TRANSFER_ID,
                java.time.OffsetDateTime.parse("2026-12-12T12:15:00Z"), ENTRY_ID,
                java.time.OffsetDateTime.parse("2026-12-12T12:00:00Z"),
                java.time.OffsetDateTime.parse("2026-12-12T12:01:00Z"));
        var lines = java.util.List.of(
                new S2RestOperationsClient.JournalLineResponse(
                        1, ACCOUNT_ID, "DEBIT", 2_500_000L, 7_500_000L),
                new S2RestOperationsClient.JournalLineResponse(
                        2, DESTINATION_ID, "CREDIT", 2_500_000L, 2_500_000L));
        var normalEntry = new S2RestOperationsClient.JournalEntryResponse(
                ENTRY_ID, 123L, "TRANSFER_INTERNAL", "TRANSFER", TRANSFER_ID,
                "transfer", new S2RestOperationsClient.Money(2_500_000L, "IRR"),
                java.time.OffsetDateTime.parse("2026-12-12T12:01:00Z"),
                java.time.LocalDate.parse("2026-12-12"), null, false,
                CORRELATION_ID.toString(), lines);
        var valid = new S2RestOperationsClient.CaptureResponse(hold, normalEntry);

        var alreadyReversed = new S2RestOperationsClient.JournalEntryResponse(
                normalEntry.entryId(), normalEntry.entryNumber(), normalEntry.entryType(),
                normalEntry.referenceType(), normalEntry.referenceId(), normalEntry.description(),
                normalEntry.total(), normalEntry.postedAt(), normalEntry.businessDate(),
                null, true, normalEntry.correlationId(), normalEntry.lines());
        var reversalEntry = new S2RestOperationsClient.JournalEntryResponse(
                normalEntry.entryId(), normalEntry.entryNumber(), normalEntry.entryType(),
                normalEntry.referenceType(), normalEntry.referenceId(), normalEntry.description(),
                normalEntry.total(), normalEntry.postedAt(), normalEntry.businessDate(),
                UUID.randomUUID(), false, normalEntry.correlationId(), normalEntry.lines());
        var missingReversalFlag = new S2RestOperationsClient.JournalEntryResponse(
                normalEntry.entryId(), normalEntry.entryNumber(), normalEntry.entryType(),
                normalEntry.referenceType(), normalEntry.referenceId(), normalEntry.description(),
                normalEntry.total(), normalEntry.postedAt(), normalEntry.businessDate(),
                null, null, normalEntry.correlationId(), normalEntry.lines());
        var invalidLineNumber = new S2RestOperationsClient.JournalEntryResponse(
                normalEntry.entryId(), normalEntry.entryNumber(), normalEntry.entryType(),
                normalEntry.referenceType(), normalEntry.referenceId(), normalEntry.description(),
                normalEntry.total(), normalEntry.postedAt(), normalEntry.businessDate(),
                null, false, normalEntry.correlationId(), java.util.List.of(
                        new S2RestOperationsClient.JournalLineResponse(
                                0, ACCOUNT_ID, "DEBIT", 2_500_000L, 7_500_000L),
                        lines.get(1)));

        assertDoesNotThrow(() -> client.validateCaptureResponse(
                valid, TRANSFER_ID, HOLD_ID,
                S2RestOperationsClient.TransferType.INTERNAL, CORRELATION_ID));
        assertThrows(S2RestOperationsClient.S2RestOutcomeUnknownException.class,
                () -> client.validateCaptureResponse(
                        new S2RestOperationsClient.CaptureResponse(hold, alreadyReversed),
                        TRANSFER_ID, HOLD_ID, S2RestOperationsClient.TransferType.INTERNAL, CORRELATION_ID));
        assertThrows(S2RestOperationsClient.S2RestOutcomeUnknownException.class,
                () -> client.validateCaptureResponse(
                        new S2RestOperationsClient.CaptureResponse(hold, reversalEntry),
                        TRANSFER_ID, HOLD_ID, S2RestOperationsClient.TransferType.INTERNAL, CORRELATION_ID));
        assertThrows(S2RestOperationsClient.S2RestOutcomeUnknownException.class,
                () -> client.validateCaptureResponse(
                        new S2RestOperationsClient.CaptureResponse(hold, missingReversalFlag),
                        TRANSFER_ID, HOLD_ID, S2RestOperationsClient.TransferType.INTERNAL, CORRELATION_ID));
        assertThrows(S2RestOperationsClient.S2RestOutcomeUnknownException.class,
                () -> client.validateCaptureResponse(
                        new S2RestOperationsClient.CaptureResponse(hold, invalidLineNumber),
                        TRANSFER_ID, HOLD_ID, S2RestOperationsClient.TransferType.INTERNAL, CORRELATION_ID));
    }

    @Test
    void serviceCredentialIsNeverSentWhenMissing() {
        S2RestOperationsClient unauthenticated = new S2RestOperationsClient(
                s2Stub.baseUrl(), 500, 1_000, 1, "");
        var command = unauthenticated.prepareRelease(TRANSFER_ID, HOLD_ID, null);

        assertThrows(S2RestOperationsClient.S2RestAuthenticationException.class,
                () -> unauthenticated.release(command, CORRELATION_ID));
        s2Stub.verify(0, postRequestedFor(urlEqualTo(
                S2RestOperationsClient.HOLDS_PATH + "/" + HOLD_ID + "/release")));
    }

    @Test
    void rejectsWhitespacePaddedOpaqueServiceTokenInsteadOfSilentlyChangingIt() {
        assertThrows(IllegalArgumentException.class,
                () -> new S2RestOperationsClient(s2Stub.baseUrl(), 500, 1_000, 1, " test-token "));
    }

    @Test
    void transferInquiryReturnsTheProviderSnapshotWithoutDependingOnRabbitMq() {
        s2Stub.stubFor(get(urlEqualTo("/api/v1/transfers/" + TRANSFER_ID + "/operations"))
                .willReturn(okJson("""
                        {"transfer_id":"%s","state":"CAPTURED","observed_at":"2026-12-12T12:00:00Z"}
                        """.formatted(TRANSFER_ID))));

        var snapshot = client.inquireTransfer(TRANSFER_ID, CORRELATION_ID);

        assertEquals("CAPTURED", snapshot.path("state").asText());
        s2Stub.verify(getRequestedFor(urlEqualTo("/api/v1/transfers/" + TRANSFER_ID + "/operations"))
                .withHeader("Authorization", equalTo("Bearer test-token"))
                .withHeader("X-Correlation-ID", equalTo(CORRELATION_ID.toString())));
    }

    @Test
    void parsesS6CommittedReversalFromTheReadOnlyTransferSnapshot() {
        s2Stub.stubFor(get(urlEqualTo("/api/v1/transfers/" + TRANSFER_ID + "/operations"))
                .willReturn(okJson("""
                        {"transfer_id":"%s","state":"REVERSED","observed_at":"2026-12-18T12:00:00Z"}
                        """.formatted(TRANSFER_ID))));

        var snapshot = client.inquireTransferState(TRANSFER_ID, CORRELATION_ID);

        assertEquals(TRANSFER_ID, snapshot.transferId());
        assertEquals(S2RestOperationsClient.TransferLedgerState.REVERSED, snapshot.state());
        assertEquals("2026-12-18T12:00:00Z", snapshot.observedAt());
        s2Stub.verify(getRequestedFor(urlEqualTo("/api/v1/transfers/" + TRANSFER_ID + "/operations"))
                .withHeader("Authorization", equalTo("Bearer test-token"))
                .withHeader("X-Correlation-ID", equalTo(CORRELATION_ID.toString())));
    }

    @Test
    void unknownTransferInquiryStateRemainsOutcomeUnknown() {
        s2Stub.stubFor(get(urlEqualTo("/api/v1/transfers/" + TRANSFER_ID + "/operations"))
                .willReturn(okJson("""
                        {"transfer_id":"%s","state":"REVERSAL_PENDING"}
                        """.formatted(TRANSFER_ID))));

        assertThrows(S2RestOperationsClient.S2RestOutcomeUnknownException.class,
                () -> client.inquireTransferState(TRANSFER_ID, CORRELATION_ID));
    }

    @Test
    void rejectsTransferInquirySnapshotForAnotherTransfer() {
        UUID otherTransferId = UUID.randomUUID();
        s2Stub.stubFor(get(urlEqualTo("/api/v1/transfers/" + TRANSFER_ID + "/operations"))
                .willReturn(okJson("""
                        {"transfer_id":"%s","state":"CAPTURED","observed_at":"2026-12-12T12:00:00Z"}
                        """.formatted(otherTransferId))));

        assertThrows(S2RestOperationsClient.S2RestOutcomeUnknownException.class,
                () -> client.inquireTransfer(TRANSFER_ID, CORRELATION_ID));
    }

    @Test
    void operationInquiryUrlEncodesTheOriginalIdempotencyKey() {
        String key = TRANSFER_ID + ":capture/attempt 1";
        s2Stub.stubFor(get(urlPathEqualTo("/api/v1/operations"))
                .withQueryParam("operation", equalTo("CAPTURE"))
                .withQueryParam("idempotency_key", equalTo(key))
                .willReturn(okJson("""
                        {"status":"COMMITTED","http_status":200,"response":{"entry":{"entry_id":"%s"}},
                         "transfer":{"transfer_id":"%s","state":"CAPTURED"}}
                        """.formatted(ENTRY_ID, TRANSFER_ID))));

        var receipt = client.inquireOperation(S2RestOperationsClient.Operation.CAPTURE, key, CORRELATION_ID);

        assertEquals(200, receipt.httpStatus());
        assertEquals(ENTRY_ID.toString(), receipt.response().path("entry").path("entry_id").asText());
    }

    @Test
    void missingOperationReceiptIsNotConvertedIntoAConfirmedFailure() {
        s2Stub.stubFor(get(urlPathEqualTo("/api/v1/operations"))
                .willReturn(aResponse().withStatus(404)));

        var error = assertThrows(S2RestOperationsClient.S2InquiryNotFoundException.class,
                () -> client.inquireOperation(S2RestOperationsClient.Operation.HOLD,
                        TRANSFER_ID + ":hold", CORRELATION_ID));

        assertTrue(error.getMessage().contains("may still commit"));
    }

    @Test
    void accountBlockedCaptureIsAContractuallyDefinitiveNoEffectRejection() {
        s2Stub.stubFor(post(urlEqualTo(S2RestOperationsClient.HOLDS_PATH + "/" + HOLD_ID + "/capture"))
                .willReturn(aResponse().withStatus(422)
                        .withHeader("Content-Type", "application/problem+json")
                        .withBody("{\"status\":422,\"code\":\"ACCOUNT_BLOCKED\"}")));
        var command = client.prepareCapture(TRANSFER_ID, HOLD_ID, true, DESTINATION_ID, null);

        var error = assertThrows(S2RestOperationsClient.S2RestMutationRejectedException.class,
                () -> client.capture(command, CORRELATION_ID));
        assertEquals("ACCOUNT_BLOCKED", error.code());
    }

    @Test
    void idempotencyKeyReuseIsNotMistakenForTheOutcomeOfTheOriginalBody() {
        s2Stub.stubFor(post(urlEqualTo(S2RestOperationsClient.HOLDS_PATH + "/" + HOLD_ID + "/release"))
                .willReturn(aResponse().withStatus(409)
                        .withHeader("Content-Type", "application/problem+json")
                        .withBody("{\"status\":409,\"code\":\"IDEMPOTENCY_KEY_REUSED\"}")));
        var command = client.prepareRelease(TRANSFER_ID, HOLD_ID, null);

        assertThrows(S2RestOperationsClient.S2RestOutcomeUnknownException.class,
                () -> client.release(command, CORRELATION_ID));
    }

    @Test
    void requiresHttpsWhenServiceCredentialIsConfiguredOutsideLoopback() {
        assertThrows(IllegalArgumentException.class,
                () -> new S2RestOperationsClient("http://s2.internal:8082", 500, 1_000, 1, "secret"));
    }

    private static String holdResponse(String status, UUID captureEntryId) {
        return """
                {
                  "hold_id":"%s","account_id":"%s","amount":{"amount":2500000,"currency":"IRR"},
                  "status":"%s","transfer_id":"%s","expires_at":"2026-12-12T12:15:00Z",
                  "capture_entry_id":%s,"created_at":"2026-12-12T12:00:00Z","resolved_at":null
                }
                """.formatted(HOLD_ID, ACCOUNT_ID, status,
                TRANSFER_ID, captureEntryId == null ? "null" : "\"" + captureEntryId + "\"");
    }

    private static String captureResponse(String entryType, UUID destinationAccountId) {
        return """
                {
                  "hold": {
                    "hold_id":"%s","account_id":"%s","amount":{"amount":2500000,"currency":"IRR"},
                    "status":"CAPTURED","transfer_id":"%s","expires_at":"2026-12-12T12:15:00Z",
                    "capture_entry_id":"%s","created_at":"2026-12-12T12:00:00Z","resolved_at":"2026-12-12T12:01:00Z"
                  },
                  "entry": {
                    "entry_id":"%s","entry_number":123,"entry_type":"%s","reference_type":"TRANSFER",
                    "reference_id":"%s","description":"transfer","total":{"amount":2500000,"currency":"IRR"},
                    "posted_at":"2026-12-12T12:01:00Z","business_date":"2026-12-12",
                    "reverses_entry_id":null,"is_reversed":false,"correlation_id":"%s",
                    "lines":[
                      {"line_no":1,"account_id":"%s","direction":"DEBIT","amount":2500000,"balance_after":7500000},
                      {"line_no":2,"account_id":"%s","direction":"CREDIT","amount":2500000,"balance_after":2500000}
                    ]
                  }
                }
                """.formatted(HOLD_ID, ACCOUNT_ID, TRANSFER_ID, ENTRY_ID,
                ENTRY_ID, entryType, TRANSFER_ID, CORRELATION_ID, ACCOUNT_ID,
                destinationAccountId == null ? CLEARING_ACCOUNT_ID : destinationAccountId);
    }

}
