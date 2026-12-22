package edu.softwarelab.starter.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import com.fasterxml.jackson.databind.ObjectMapper;
import edu.softwarelab.starter.domain.S2RestOperationRepository;
import edu.softwarelab.starter.domain.S2RestOperationRepository.RestOperation;
import edu.softwarelab.starter.domain.S2HoldOperationRepository;
import edu.softwarelab.starter.domain.S2HoldOperationRepository.HoldOperation;
import edu.softwarelab.starter.domain.Transfer;
import edu.softwarelab.starter.domain.TransferRepository;
import edu.softwarelab.starter.domain.TransferStatus;
import edu.softwarelab.starter.integration.s2.S2RestOperationsClient;
import edu.softwarelab.starter.integration.s2.S2RestOperationsClient.CaptureCommand;
import edu.softwarelab.starter.integration.s2.S2RestOperationsClient.HoldResponse;
import edu.softwarelab.starter.integration.s2.S2RestOperationsClient.CaptureResponse;
import edu.softwarelab.starter.integration.s2.S2RestOperationsClient.JournalEntryResponse;
import edu.softwarelab.starter.integration.s2.S2RestOperationsClient.Money;
import edu.softwarelab.starter.integration.s2.S2RestOperationsClient.TransferType;
import edu.softwarelab.starter.integration.s2.S2RestOperationsClient.ReleaseCommand;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class S2RestMutationServiceTest {
    private static final UUID TRANSFER_ID = UUID.randomUUID();
    private static final UUID HOLD_ID = UUID.randomUUID();
    private static final UUID DESTINATION_ID = UUID.randomUUID();
    private static final UUID CORRELATION_ID = UUID.randomUUID();
    private static final UUID SOURCE_ID = UUID.randomUUID();
    private static final UUID CLEARING_ACCOUNT_ID = UUID.randomUUID();

    private S2RestOperationsClient client;
    private S2RestOperationRepository operations;
    private TransferRepository transfers;
    private S2HoldOperationRepository holdOperations;
    private S2RestMutationService service;
    private Transfer transfer;
    private HoldOperation persistedHold;
    private ObjectMapper mapper;
    private ReleaseCommand command;
    private RestOperation pending;
    private HoldResponse released;

    @BeforeEach
    void setUp() throws Exception {
        client = mock(S2RestOperationsClient.class);
        operations = mock(S2RestOperationRepository.class);
        transfers = mock(TransferRepository.class);
        holdOperations = mock(S2HoldOperationRepository.class);
        mapper = new ObjectMapper().findAndRegisterModules();
        service = new S2RestMutationService(client, operations, transfers, holdOperations, mapper,
                CLEARING_ACCOUNT_ID.toString());
        command = new ReleaseCommand(TRANSFER_ID + ":release", TRANSFER_ID, HOLD_ID, "");
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        transfer = new Transfer(TRANSFER_ID, "001200456789", "001200987654", null,
                SOURCE_ID, DESTINATION_ID, 2_500_000L, "IRR", TransferStatus.COMPENSATING,
                true, "S2 REST mutation test", "idem-s2-rest-" + TRANSFER_ID,
                CORRELATION_ID, "a".repeat(64), "APPROVED", 10, null, now, now, 1L);
        HoldResponse activeHold = new HoldResponse(HOLD_ID, SOURCE_ID, new Money(2_500_000L, "IRR"),
                "ACTIVE", TRANSFER_ID, now.plusMinutes(15), null, now, now);
        persistedHold = new HoldOperation(TRANSFER_ID, TRANSFER_ID + ":hold",
                mapper.writeValueAsString(activeHold), "APPLIED", HOLD_ID,
                mapper.writeValueAsString(activeHold), null, now, now);
        when(transfers.findById(TRANSFER_ID)).thenReturn(java.util.Optional.of(transfer));
        when(holdOperations.findByTransferId(TRANSFER_ID)).thenReturn(java.util.Optional.of(persistedHold));
        pending = new RestOperation(UUID.randomUUID(), TRANSFER_ID, CORRELATION_ID, "RELEASE",
                command.idempotencyKey(), HOLD_ID, "", "PENDING", null, null, null, now, now);
        released = new HoldResponse(HOLD_ID, SOURCE_ID, new Money(2_500_000L, "IRR"),
                "RELEASED", TRANSFER_ID, now.plusMinutes(15), null, now, now);
        when(client.validateReleaseResponse(any(HoldResponse.class), eq(TRANSFER_ID), eq(HOLD_ID),
                eq(SOURCE_ID), eq(2_500_000L))).thenAnswer(invocation -> invocation.getArgument(0));
        when(client.validateCaptureResponse(any(CaptureResponse.class), eq(TRANSFER_ID), eq(HOLD_ID),
                any(TransferType.class), eq(CORRELATION_ID), eq(SOURCE_ID), eq(DESTINATION_ID), eq(2_500_000L)))
                .thenAnswer(invocation -> invocation.getArgument(0));
        when(client.validateCaptureResponse(any(CaptureResponse.class), eq(TRANSFER_ID), eq(HOLD_ID),
                eq(TransferType.EXTERNAL), eq(CORRELATION_ID), eq(SOURCE_ID),
                eq(CLEARING_ACCOUNT_ID), eq(2_500_000L)))
                .thenAnswer(invocation -> invocation.getArgument(0));
        when(client.prepareRelease(TRANSFER_ID, HOLD_ID, null)).thenReturn(command);
        when(operations.prepare(TRANSFER_ID, CORRELATION_ID, "RELEASE", command.idempotencyKey(), HOLD_ID, ""))
                .thenReturn(pending);
    }

    @Test
    void persistsRequestBeforeDispatchAndStoresConfirmedRelease() throws Exception {
        when(client.release(command, CORRELATION_ID)).thenReturn(released);
        when(operations.markApplied(eq(TRANSFER_ID), eq("RELEASE"), eq(HOLD_ID), anyString()))
                .thenAnswer(invocation -> operation("APPLIED", invocation.getArgument(3)));

        HoldResponse result = service.release(TRANSFER_ID, HOLD_ID, CORRELATION_ID, null);

        assertEquals("RELEASED", result.status());
        InOrder order = inOrder(client, operations);
        order.verify(client).prepareRelease(TRANSFER_ID, HOLD_ID, null);
        order.verify(operations).prepare(TRANSFER_ID, CORRELATION_ID, "RELEASE", command.idempotencyKey(), HOLD_ID, "");
        order.verify(client).release(command, CORRELATION_ID);
        order.verify(client).validateReleaseResponse(released, TRANSFER_ID, HOLD_ID, SOURCE_ID, 2_500_000L);
        order.verify(operations).markApplied(eq(TRANSFER_ID), eq("RELEASE"), eq(HOLD_ID), anyString());
    }

    @Test
    void replaysPersistedAppliedResponseWithoutCallingProviderAgain() throws Exception {
        String body = mapper.writeValueAsString(released);
        when(operations.prepare(TRANSFER_ID, CORRELATION_ID, "RELEASE", command.idempotencyKey(), HOLD_ID, ""))
                .thenReturn(operation("APPLIED", body));

        HoldResponse result = service.release(TRANSFER_ID, HOLD_ID, CORRELATION_ID, null);

        assertEquals(HOLD_ID, result.holdId());
        assertEquals("RELEASED", result.status());
        verify(client).prepareRelease(TRANSFER_ID, HOLD_ID, null);
        verify(client, never()).release(any(), any());
        verify(operations, never()).markApplied(any(), anyString(), any(), anyString());
    }

    @Test
    void timeoutPersistsUnknownAndNeverTurnsItIntoARejection() {
        when(client.release(command, CORRELATION_ID))
                .thenThrow(new S2RestOperationsClient.S2RestOutcomeUnknownException("read timeout"));
        when(operations.markUnknown(TRANSFER_ID, "RELEASE", "OUTCOME_UNKNOWN"))
                .thenReturn(operation("UNKNOWN", null));

        assertThrows(S2RestOperationsClient.S2RestOutcomeUnknownException.class,
                () -> service.release(TRANSFER_ID, HOLD_ID, CORRELATION_ID, null));
        verify(operations).markUnknown(TRANSFER_ID, "RELEASE", "OUTCOME_UNKNOWN");
        verify(operations, never()).markRejected(any(), anyString(), anyString());
    }

    @Test
    void lateTimeoutDoesNotOverwriteAConcurrentConfirmedSuccess() {
        when(client.release(command, CORRELATION_ID))
                .thenThrow(new S2RestOperationsClient.S2RestOutcomeUnknownException("timeout"));
        when(operations.markUnknown(TRANSFER_ID, "RELEASE", "OUTCOME_UNKNOWN"))
                .thenReturn(operation("APPLIED", json(released)));

        HoldResponse result = service.release(TRANSFER_ID, HOLD_ID, CORRELATION_ID, null);

        assertEquals("RELEASED", result.status());
    }

    @Test
    void concurrentAppliedReceiptIsStillValidatedBeforeReturningAfterTimeout() {
        HoldResponse wrongAccount = new HoldResponse(HOLD_ID, DESTINATION_ID,
                new Money(2_500_000L, "IRR"), "RELEASED", TRANSFER_ID,
                released.expiresAt(), null, released.createdAt(), released.resolvedAt());
        when(client.release(command, CORRELATION_ID))
                .thenThrow(new S2RestOperationsClient.S2RestOutcomeUnknownException("timeout"));
        when(operations.markUnknown(TRANSFER_ID, "RELEASE", "OUTCOME_UNKNOWN"))
                .thenReturn(operation("APPLIED", json(wrongAccount)));
        doAnswer(invocation -> {
            HoldResponse response = invocation.getArgument(0);
            if (!SOURCE_ID.equals(response.accountId())) {
                throw new S2RestOperationsClient.S2RestOutcomeUnknownException(
                        "concurrent APPLIED receipt has the wrong source account");
            }
            return response;
        }).when(client).validateReleaseResponse(
                any(HoldResponse.class), eq(TRANSFER_ID), eq(HOLD_ID), eq(SOURCE_ID), eq(2_500_000L));

        assertThrows(S2RestOperationsClient.S2RestOutcomeUnknownException.class,
                () -> service.release(TRANSFER_ID, HOLD_ID, CORRELATION_ID, null));

        verify(client).validateReleaseResponse(wrongAccount, TRANSFER_ID, HOLD_ID, SOURCE_ID, 2_500_000L);
    }

    @Test
    void definitiveRejectionIsPersistedButDoesNotOverwriteAnAppliedRace() {
        when(client.release(command, CORRELATION_ID)).thenThrow(
                new S2RestOperationsClient.S2RestMutationRejectedException(409, "HOLD_ALREADY_CAPTURED", null));
        when(operations.markRejected(TRANSFER_ID, "RELEASE", "409:HOLD_ALREADY_CAPTURED"))
                .thenReturn(operation("APPLIED", json(released)));

        HoldResponse result = service.release(TRANSFER_ID, HOLD_ID, CORRELATION_ID, null);

        assertEquals("RELEASED", result.status());
    }

    @Test
    void persistsCaptureIdentityBeforeDispatchAndStoresTheJournalEntryId() throws Exception {
        UUID entryId = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        CaptureCommand captureCommand = new CaptureCommand(
                TRANSFER_ID + ":capture", TRANSFER_ID, HOLD_ID,
                "{\"transfer_type\":\"INTERNAL\",\"destination_account_id\":\"" + DESTINATION_ID + "\"}",
                TransferType.INTERNAL);
        CaptureResponse captureResponse = new CaptureResponse(releasedWithStatus("CAPTURED", entryId),
                new JournalEntryResponse(entryId, 1L, "TRANSFER_INTERNAL", "TRANSFER", TRANSFER_ID,
                        "internal transfer", new Money(2_500_000L, "IRR"), now, now.toLocalDate(),
                        null, false, CORRELATION_ID.toString(), java.util.List.of(
                                new S2RestOperationsClient.JournalLineResponse(
                                        1, SOURCE_ID, "DEBIT", 2_500_000L, 7_500_000L),
                                new S2RestOperationsClient.JournalLineResponse(
                                        2, DESTINATION_ID, "CREDIT", 2_500_000L, 2_500_000L))));
        RestOperation capturePending = new RestOperation(UUID.randomUUID(), TRANSFER_ID, CORRELATION_ID, "CAPTURE",
                captureCommand.idempotencyKey(), HOLD_ID, captureCommand.requestBody(), "PENDING",
                null, null, null, now, now);
        when(client.prepareCapture(TRANSFER_ID, HOLD_ID, true, DESTINATION_ID, "memo"))
                .thenReturn(captureCommand);
        when(operations.prepare(TRANSFER_ID, CORRELATION_ID, "CAPTURE", captureCommand.idempotencyKey(),
                HOLD_ID, captureCommand.requestBody())).thenReturn(capturePending);
        when(client.capture(captureCommand, CORRELATION_ID)).thenReturn(captureResponse);
        when(operations.markApplied(eq(TRANSFER_ID), eq("CAPTURE"), eq(entryId), anyString()))
                .thenAnswer(invocation -> new RestOperation(UUID.randomUUID(), TRANSFER_ID, CORRELATION_ID, "CAPTURE",
                        captureCommand.idempotencyKey(), HOLD_ID, captureCommand.requestBody(), "APPLIED",
                        entryId, invocation.getArgument(3), null, now, now));

        CaptureResponse result = service.capture(
                TRANSFER_ID, HOLD_ID, DESTINATION_ID, true, "memo", CORRELATION_ID);

        assertEquals(entryId, result.entry().entryId());
        InOrder order = inOrder(client, operations);
        order.verify(client).prepareCapture(TRANSFER_ID, HOLD_ID, true, DESTINATION_ID, "memo");
        order.verify(operations).prepare(TRANSFER_ID, CORRELATION_ID, "CAPTURE", captureCommand.idempotencyKey(),
                HOLD_ID, captureCommand.requestBody());
        order.verify(client).capture(captureCommand, CORRELATION_ID);
        order.verify(client).validateCaptureResponse(captureResponse, TRANSFER_ID, HOLD_ID,
                TransferType.INTERNAL, CORRELATION_ID, SOURCE_ID, DESTINATION_ID, 2_500_000L);
        order.verify(operations).markApplied(eq(TRANSFER_ID), eq("CAPTURE"), eq(entryId), anyString());
    }

    @Test
    void externalCaptureUsesTheConfiguredClearingAccountAsTheJournalCounterparty() throws Exception {
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        Transfer externalTransfer = new Transfer(
                TRANSFER_ID, "001200456789", null, "IR123456789012345678901234",
                SOURCE_ID, null, 2_500_000L, "IRR", TransferStatus.COMPENSATING,
                false, "external transfer", "idem-s2-external-" + TRANSFER_ID,
                CORRELATION_ID, "b".repeat(64), "APPROVED", 10, null, now, now, 1L);
        when(transfers.findById(TRANSFER_ID)).thenReturn(java.util.Optional.of(externalTransfer));

        UUID externalEntryId = UUID.randomUUID();
        CaptureCommand externalCommand = new CaptureCommand(
                TRANSFER_ID + ":capture", TRANSFER_ID, HOLD_ID,
                "{\"transfer_type\":\"EXTERNAL\"}", TransferType.EXTERNAL);
        CaptureResponse externalResponse = new CaptureResponse(releasedWithStatus("CAPTURED", externalEntryId),
                new JournalEntryResponse(externalEntryId, 2L, "TRANSFER_EXTERNAL", "TRANSFER",
                        TRANSFER_ID, "external transfer", new Money(2_500_000L, "IRR"),
                        now, now.toLocalDate(), null, false, CORRELATION_ID.toString(), java.util.List.of(
                                new S2RestOperationsClient.JournalLineResponse(
                                        1, SOURCE_ID, "DEBIT", 2_500_000L, 7_500_000L),
                                new S2RestOperationsClient.JournalLineResponse(
                                        2, CLEARING_ACCOUNT_ID, "CREDIT", 2_500_000L, 2_500_000L))));
        RestOperation externalPending = new RestOperation(UUID.randomUUID(), TRANSFER_ID,
                CORRELATION_ID, "CAPTURE", externalCommand.idempotencyKey(), HOLD_ID,
                externalCommand.requestBody(), "PENDING", null, null, null, now, now);
        when(client.prepareCapture(TRANSFER_ID, HOLD_ID, false, null, "memo")).thenReturn(externalCommand);
        when(operations.prepare(TRANSFER_ID, CORRELATION_ID, "CAPTURE",
                externalCommand.idempotencyKey(), HOLD_ID, externalCommand.requestBody()))
                .thenReturn(externalPending);
        when(client.capture(externalCommand, CORRELATION_ID)).thenReturn(externalResponse);
        when(operations.markApplied(eq(TRANSFER_ID), eq("CAPTURE"), any(), anyString()))
                .thenAnswer(invocation -> operation("APPLIED", invocation.getArgument(3)));

        CaptureResponse result = service.capture(
                TRANSFER_ID, HOLD_ID, null, false, "memo", CORRELATION_ID);

        assertEquals(externalResponse.entry().entryId(), result.entry().entryId());
        // Validate the live provider receipt before persistence and validate the stored replay again.
        verify(client, times(2)).validateCaptureResponse(externalResponse, TRANSFER_ID, HOLD_ID,
                TransferType.EXTERNAL, CORRELATION_ID, SOURCE_ID, CLEARING_ACCOUNT_ID, 2_500_000L);
    }

    @Test
    void refusesMutationWhenThePersistedHoldIsNotConfirmedApplied() {
        when(holdOperations.findByTransferId(TRANSFER_ID)).thenReturn(java.util.Optional.of(
                new HoldOperation(TRANSFER_ID, TRANSFER_ID + ":hold", "{}", "UNKNOWN", HOLD_ID,
                        null, "OUTCOME_UNKNOWN", pending.createdAt(), pending.updatedAt())));

        assertThrows(S2RestOperationsClient.S2RestOutcomeUnknownException.class,
                () -> service.release(TRANSFER_ID, HOLD_ID, CORRELATION_ID, null));

        verify(client, never()).release(any(), any());
        verify(operations, never()).prepare(any(), any(), anyString(), anyString(), any(), anyString());
    }

    @Test
    void externalCaptureFailsClosedWithoutAuthoritativeClearingAccountId() {
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        Transfer externalTransfer = new Transfer(
                TRANSFER_ID, "001200456789", null, "IR123456789012345678901234",
                SOURCE_ID, null, 2_500_000L, "IRR", TransferStatus.COMPENSATING,
                false, "external transfer", "idem-s2-external-" + TRANSFER_ID,
                CORRELATION_ID, "b".repeat(64), "APPROVED", 10, null, now, now, 1L);
        when(transfers.findById(TRANSFER_ID)).thenReturn(java.util.Optional.of(externalTransfer));

        S2RestMutationService unconfigured = new S2RestMutationService(
                client, operations, transfers, holdOperations, mapper, "");

        assertThrows(S2RestOperationsClient.S2RestOutcomeUnknownException.class,
                () -> unconfigured.capture(TRANSFER_ID, HOLD_ID, null, false, "memo", CORRELATION_ID));

        verify(client, never()).prepareCapture(any(), any(), anyBoolean(), any(), anyString());
        verify(client, never()).capture(any(), any());
        verify(operations, never()).prepare(any(), any(), anyString(), anyString(), any(), anyString());
    }

    @Test
    void inconsistentReleaseAccountOrAmountNeverBecomesApplied() {
        HoldResponse wrongAccount = new HoldResponse(HOLD_ID, UUID.randomUUID(),
                new Money(2_500_000L, "IRR"), "RELEASED", TRANSFER_ID,
                released.expiresAt(), null, released.createdAt(), released.resolvedAt());
        when(client.release(command, CORRELATION_ID)).thenReturn(wrongAccount);
        when(client.validateReleaseResponse(wrongAccount, TRANSFER_ID, HOLD_ID, SOURCE_ID, 2_500_000L))
                .thenThrow(new S2RestOperationsClient.S2RestOutcomeUnknownException("wrong account"));
        when(operations.markUnknown(TRANSFER_ID, "RELEASE", "OUTCOME_UNKNOWN"))
                .thenReturn(operation("UNKNOWN", null));

        assertThrows(S2RestOperationsClient.S2RestOutcomeUnknownException.class,
                () -> service.release(TRANSFER_ID, HOLD_ID, CORRELATION_ID, null));

        verify(operations, never()).markApplied(any(), anyString(), any(), anyString());
    }

    @Test
    void databaseFailureAfterProviderSuccessRemainsOutcomeUnknownAndLeavesRecoveryIdentity() {
        when(client.release(command, CORRELATION_ID)).thenReturn(released);
        when(operations.markApplied(eq(TRANSFER_ID), eq("RELEASE"), eq(HOLD_ID), anyString()))
                .thenThrow(new IllegalStateException("database unavailable"));
        when(operations.markUnknown(TRANSFER_ID, "RELEASE", "RESULT_PERSISTENCE_UNKNOWN"))
                .thenReturn(operation("UNKNOWN", null));

        assertThrows(S2RestOperationsClient.S2RestOutcomeUnknownException.class,
                () -> service.release(TRANSFER_ID, HOLD_ID, CORRELATION_ID, null));
        verify(operations).markUnknown(TRANSFER_ID, "RELEASE", "RESULT_PERSISTENCE_UNKNOWN");
    }

    @Test
    void recoversCommittedReleaseFromOperationInquiryAndPersistsOriginalResponse() throws Exception {
        String body = json(released);
        RestOperation unknown = new RestOperation(UUID.randomUUID(), TRANSFER_ID, CORRELATION_ID,
                "RELEASE", command.idempotencyKey(), HOLD_ID, "", "UNKNOWN", null, null,
                "OUTCOME_UNKNOWN", OffsetDateTime.now(ZoneOffset.UTC), OffsetDateTime.now(ZoneOffset.UTC));
        when(operations.find(TRANSFER_ID, "RELEASE")).thenReturn(java.util.Optional.of(unknown));
        when(client.inquireOperation(S2RestOperationsClient.Operation.RELEASE,
                command.idempotencyKey(), CORRELATION_ID))
                .thenReturn(new S2RestOperationsClient.OperationReceipt(200,
                        mapper.readTree(body), transferSnapshot(TRANSFER_ID)));
        // The adapter is mocked in this service test, so explicitly preserve
        // the production response-validation contract instead of returning Mockito's null.
        when(client.validateReleaseResponse(any(HoldResponse.class), eq(TRANSFER_ID), eq(HOLD_ID),
                eq(SOURCE_ID), eq(2_500_000L)))
                .thenAnswer(invocation -> invocation.getArgument(0));
        when(operations.markApplied(eq(TRANSFER_ID), eq("RELEASE"), eq(HOLD_ID), anyString()))
                .thenAnswer(invocation -> operation("APPLIED", invocation.getArgument(3)));
        when(operations.markUnknown(TRANSFER_ID, "RELEASE", "INQUIRY_RECEIPT_INVALID"))
                .thenReturn(unknown);

        RestOperation recovered = service.recoverOperation(TRANSFER_ID, "RELEASE");

        assertEquals("APPLIED", recovered.status());
        verify(client).inquireOperation(S2RestOperationsClient.Operation.RELEASE,
                command.idempotencyKey(), CORRELATION_ID);
        ArgumentCaptor<String> persistedResponse = ArgumentCaptor.forClass(String.class);
        verify(operations).markApplied(eq(TRANSFER_ID), eq("RELEASE"), eq(HOLD_ID),
                persistedResponse.capture());
        assertEquals(mapper.readTree(body), mapper.readTree(persistedResponse.getValue()));
        verify(operations, never()).markUnknown(any(), anyString(), anyString());
        verify(operations, never()).markRejected(any(), anyString(), anyString());
    }

    @Test
    void missingInquiryReceiptKeepsPersistedMutationUnknown() {
        RestOperation unknown = new RestOperation(UUID.randomUUID(), TRANSFER_ID, CORRELATION_ID,
                "RELEASE", command.idempotencyKey(), HOLD_ID, "", "UNKNOWN", null, null,
                "OUTCOME_UNKNOWN", OffsetDateTime.now(ZoneOffset.UTC), OffsetDateTime.now(ZoneOffset.UTC));
        when(operations.find(TRANSFER_ID, "RELEASE")).thenReturn(java.util.Optional.of(unknown));
        when(client.inquireOperation(S2RestOperationsClient.Operation.RELEASE,
                command.idempotencyKey(), CORRELATION_ID))
                .thenThrow(new S2RestOperationsClient.S2InquiryNotFoundException("not visible yet", null));
        when(operations.markUnknown(TRANSFER_ID, "RELEASE", "INQUIRY_NOT_FOUND_OR_NOT_COMMITTED"))
                .thenReturn(unknown);

        RestOperation recovered = service.recoverOperation(TRANSFER_ID, "RELEASE");

        assertEquals("UNKNOWN", recovered.status());
        verify(operations, never()).markRejected(any(), anyString(), anyString());
        verify(operations, never()).markApplied(any(), anyString(), any(), anyString());
    }

    @Test
    void rejectsInquiryReceiptThatDoesNotMatchPersistedHoldIdentity() throws Exception {
        HoldResponse wrongHold = new HoldResponse(UUID.randomUUID(), released.accountId(), released.amount(),
                "RELEASED", TRANSFER_ID, released.expiresAt(), null, released.createdAt(), released.resolvedAt());
        RestOperation unknown = new RestOperation(UUID.randomUUID(), TRANSFER_ID, CORRELATION_ID,
                "RELEASE", command.idempotencyKey(), HOLD_ID, "", "UNKNOWN", null, null,
                "OUTCOME_UNKNOWN", OffsetDateTime.now(ZoneOffset.UTC), OffsetDateTime.now(ZoneOffset.UTC));
        when(operations.find(TRANSFER_ID, "RELEASE")).thenReturn(java.util.Optional.of(unknown));
        when(client.inquireOperation(S2RestOperationsClient.Operation.RELEASE,
                command.idempotencyKey(), CORRELATION_ID))
                .thenReturn(new S2RestOperationsClient.OperationReceipt(200,
                        mapper.valueToTree(wrongHold), transferSnapshot(TRANSFER_ID)));
        doAnswer(invocation -> {
            HoldResponse response = invocation.getArgument(0);
            if (!HOLD_ID.equals(response.holdId())
                    || !TRANSFER_ID.equals(response.transferId())) {
                throw new S2RestOperationsClient.S2RestOutcomeUnknownException(
                        "S2 Release receipt does not match the persisted Hold/transfer identity");
            }
            return response;
        }).when(client).validateReleaseResponse(
                any(HoldResponse.class), eq(TRANSFER_ID), eq(HOLD_ID), eq(SOURCE_ID), eq(2_500_000L));
        when(operations.markUnknown(TRANSFER_ID, "RELEASE", "INQUIRY_RECEIPT_INVALID"))
                .thenReturn(unknown);

        assertThrows(S2RestOperationsClient.S2RestOutcomeUnknownException.class,
                () -> service.recoverOperation(TRANSFER_ID, "RELEASE"));
        verify(operations, never()).markApplied(any(), anyString(), any(), anyString());
    }

    @Test
    void rejectsCommittedReceiptWhoseCurrentTransferSnapshotBelongsToAnotherTransfer() throws Exception {
        String body = json(released);
        UUID otherTransferId = UUID.randomUUID();
        RestOperation unknown = new RestOperation(UUID.randomUUID(), TRANSFER_ID, CORRELATION_ID,
                "RELEASE", command.idempotencyKey(), HOLD_ID, "", "UNKNOWN", null, null,
                "OUTCOME_UNKNOWN", OffsetDateTime.now(ZoneOffset.UTC), OffsetDateTime.now(ZoneOffset.UTC));
        when(operations.find(TRANSFER_ID, "RELEASE")).thenReturn(java.util.Optional.of(unknown));
        when(client.inquireOperation(S2RestOperationsClient.Operation.RELEASE,
                command.idempotencyKey(), CORRELATION_ID))
                .thenReturn(new S2RestOperationsClient.OperationReceipt(200,
                        mapper.readTree(body), transferSnapshot(otherTransferId)));
        when(operations.markUnknown(TRANSFER_ID, "RELEASE", "INQUIRY_RECEIPT_INVALID"))
                .thenReturn(unknown);

        assertThrows(S2RestOperationsClient.S2RestOutcomeUnknownException.class,
                () -> service.recoverOperation(TRANSFER_ID, "RELEASE"));

        verify(operations).markUnknown(TRANSFER_ID, "RELEASE", "INQUIRY_RECEIPT_INVALID");
        verify(client, never()).validateReleaseResponse(
                any(HoldResponse.class), eq(TRANSFER_ID), eq(HOLD_ID), eq(SOURCE_ID), eq(2_500_000L));
        verify(operations, never()).markApplied(any(), anyString(), any(), anyString());
        verify(operations, never()).markRejected(any(), anyString(), anyString());
    }

    private com.fasterxml.jackson.databind.JsonNode transferSnapshot(UUID id) {
        return mapper.createObjectNode()
                .put("transfer_id", id.toString())
                .put("state", "RELEASED");
    }

    private HoldResponse releasedWithStatus(String status, UUID captureEntryId) {
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        return new HoldResponse(HOLD_ID, SOURCE_ID, new Money(2_500_000L, "IRR"),
                status, TRANSFER_ID, now.plusMinutes(15), captureEntryId, now, now);
    }

    private RestOperation operation(String status, String responseBody) {
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        return new RestOperation(UUID.randomUUID(), TRANSFER_ID, CORRELATION_ID, "RELEASE", command.idempotencyKey(),
                HOLD_ID, "", status, "APPLIED".equals(status) ? HOLD_ID : null,
                responseBody, null, now, now);
    }

    private String json(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }
}
