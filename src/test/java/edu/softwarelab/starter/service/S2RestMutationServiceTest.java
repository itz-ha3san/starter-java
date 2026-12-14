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
import edu.softwarelab.starter.integration.s2.S2RestOperationsClient;
import edu.softwarelab.starter.integration.s2.S2RestOperationsClient.CaptureCommand;
import edu.softwarelab.starter.integration.s2.S2RestOperationsClient.HoldResponse;
import edu.softwarelab.starter.integration.s2.S2RestOperationsClient.CaptureResponse;
import edu.softwarelab.starter.integration.s2.S2RestOperationsClient.JournalEntryResponse;
import edu.softwarelab.starter.integration.s2.S2RestOperationsClient.Money;
import edu.softwarelab.starter.integration.s2.S2RestOperationsClient.ReverseCommand;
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

    private S2RestOperationsClient client;
    private S2RestOperationRepository operations;
    private S2RestMutationService service;
    private ObjectMapper mapper;
    private ReleaseCommand command;
    private RestOperation pending;
    private HoldResponse released;

    @BeforeEach
    void setUp() {
        client = mock(S2RestOperationsClient.class);
        operations = mock(S2RestOperationRepository.class);
        mapper = new ObjectMapper().findAndRegisterModules();
        service = new S2RestMutationService(client, operations, mapper);
        command = new ReleaseCommand(TRANSFER_ID + ":release", TRANSFER_ID, HOLD_ID, "");
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        pending = new RestOperation(UUID.randomUUID(), TRANSFER_ID, CORRELATION_ID, "RELEASE",
                command.idempotencyKey(), HOLD_ID, "", "PENDING", null, null, null, now, now);
        released = new HoldResponse(HOLD_ID, UUID.randomUUID(), new Money(2_500_000L, "IRR"),
                "RELEASED", TRANSFER_ID, now.plusMinutes(15), null, now, now);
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
                "{\"transfer_type\":\"INTERNAL\",\"destination_account_id\":\"" + UUID.randomUUID() + "\"}",
                TransferType.INTERNAL);
        CaptureResponse captureResponse = new CaptureResponse(releasedWithStatus("CAPTURED", entryId),
                new JournalEntryResponse(entryId, 1L, "TRANSFER_INTERNAL", "TRANSFER", TRANSFER_ID,
                        "internal transfer", new Money(2_500_000L, "IRR"), now, now.toLocalDate(),
                        null, false, CORRELATION_ID.toString(), java.util.List.of()));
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
        order.verify(operations).markApplied(eq(TRANSFER_ID), eq("CAPTURE"), eq(entryId), anyString());
    }

    @Test
    void persistsReverseIdentityAndReversalEntryIdBeforeReturningSuccess() throws Exception {
        UUID originalEntryId = UUID.randomUUID();
        UUID reversalEntryId = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        ReverseCommand reverseCommand = new ReverseCommand(
                TRANSFER_ID + ":reverse", TRANSFER_ID, originalEntryId,
                "{\"reason\":\"settlement rejected\",\"case_id\":\"case-1\"}");
        JournalEntryResponse reversal = new JournalEntryResponse(reversalEntryId, 2L, "REVERSAL",
                "TRANSFER", TRANSFER_ID, "reversal", new Money(2_500_000L, "IRR"), now,
                now.toLocalDate(), originalEntryId, false, CORRELATION_ID.toString(), java.util.List.of());
        RestOperation reversePending = new RestOperation(UUID.randomUUID(), TRANSFER_ID, CORRELATION_ID, "REVERSE",
                reverseCommand.idempotencyKey(), originalEntryId, reverseCommand.requestBody(), "PENDING",
                null, null, null, now, now);
        when(client.prepareReverse(TRANSFER_ID, originalEntryId, "settlement rejected", "case-1"))
                .thenReturn(reverseCommand);
        when(operations.prepare(TRANSFER_ID, CORRELATION_ID, "REVERSE", reverseCommand.idempotencyKey(),
                originalEntryId, reverseCommand.requestBody())).thenReturn(reversePending);
        when(client.reverse(reverseCommand, CORRELATION_ID)).thenReturn(reversal);
        when(operations.markApplied(eq(TRANSFER_ID), eq("REVERSE"), eq(reversalEntryId), anyString()))
                .thenAnswer(invocation -> new RestOperation(UUID.randomUUID(), TRANSFER_ID, CORRELATION_ID, "REVERSE",
                        reverseCommand.idempotencyKey(), originalEntryId, reverseCommand.requestBody(), "APPLIED",
                        reversalEntryId, invocation.getArgument(3), null, now, now));

        JournalEntryResponse result = service.reverse(
                TRANSFER_ID, originalEntryId, "settlement rejected", "case-1", CORRELATION_ID);

        assertEquals(reversalEntryId, result.entryId());
        InOrder order = inOrder(client, operations);
        order.verify(client).prepareReverse(TRANSFER_ID, originalEntryId, "settlement rejected", "case-1");
        order.verify(operations).prepare(TRANSFER_ID, CORRELATION_ID, "REVERSE", reverseCommand.idempotencyKey(),
                originalEntryId, reverseCommand.requestBody());
        order.verify(client).reverse(reverseCommand, CORRELATION_ID);
        order.verify(operations).markApplied(eq(TRANSFER_ID), eq("REVERSE"), eq(reversalEntryId), anyString());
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
        when(client.validateReleaseResponse(any(HoldResponse.class), eq(TRANSFER_ID), eq(HOLD_ID)))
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
                any(HoldResponse.class), eq(TRANSFER_ID), eq(HOLD_ID));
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
                any(HoldResponse.class), eq(TRANSFER_ID), eq(HOLD_ID));
        verify(operations, never()).markApplied(any(), anyString(), any(), anyString());
        verify(operations, never()).markRejected(any(), anyString(), anyString());
    }

    @Test
    void reverseInsufficientFundsRemainsRetryableWithTheSamePersistedIdentity() {
        UUID originalEntryId = UUID.randomUUID();
        ReverseCommand reverseCommand = new ReverseCommand(TRANSFER_ID + ":reverse", TRANSFER_ID,
                originalEntryId, "{\"reason\":\"settlement rejected\"}");
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        RestOperation pendingReverse = new RestOperation(UUID.randomUUID(), TRANSFER_ID, CORRELATION_ID,
                "REVERSE", reverseCommand.idempotencyKey(), originalEntryId, reverseCommand.requestBody(),
                "PENDING", null, null, null, now, now);
        RestOperation unknownReverse = new RestOperation(pendingReverse.operationId(), TRANSFER_ID, CORRELATION_ID,
                "REVERSE", reverseCommand.idempotencyKey(), originalEntryId, reverseCommand.requestBody(),
                "UNKNOWN", null, null, "RETRYABLE_NO_EFFECT_422:INSUFFICIENT_FUNDS", now, now);
        when(client.prepareReverse(TRANSFER_ID, originalEntryId, "settlement rejected", null))
                .thenReturn(reverseCommand);
        when(operations.prepare(TRANSFER_ID, CORRELATION_ID, "REVERSE", reverseCommand.idempotencyKey(),
                originalEntryId, reverseCommand.requestBody())).thenReturn(pendingReverse, unknownReverse);
        UUID reversalId = UUID.randomUUID();
        OffsetDateTime postedAt = OffsetDateTime.now(ZoneOffset.UTC);
        JournalEntryResponse reversal = new JournalEntryResponse(reversalId, 1L, "REVERSAL", "TRANSFER",
                TRANSFER_ID, "reversal", new Money(2_500_000L, "IRR"), postedAt, postedAt.toLocalDate(),
                originalEntryId, false, CORRELATION_ID.toString(), java.util.List.of());
        when(client.reverse(reverseCommand, CORRELATION_ID)).thenThrow(
                new S2RestOperationsClient.S2RestRetryableMutationException(422, "INSUFFICIENT_FUNDS", null))
                .thenReturn(reversal);
        when(operations.markUnknown(TRANSFER_ID, "REVERSE", "RETRYABLE_NO_EFFECT_422:INSUFFICIENT_FUNDS"))
                .thenReturn(unknownReverse);
        when(operations.markApplied(eq(TRANSFER_ID), eq("REVERSE"), eq(reversalId), anyString()))
                .thenAnswer(invocation -> new RestOperation(pendingReverse.operationId(), TRANSFER_ID,
                        CORRELATION_ID, "REVERSE", reverseCommand.idempotencyKey(), originalEntryId,
                        reverseCommand.requestBody(), "APPLIED", reversalId, invocation.getArgument(3), null, now, now));

        assertThrows(S2RestOperationsClient.S2RestRetryableMutationException.class,
                () -> service.reverse(TRANSFER_ID, originalEntryId,
                        "settlement rejected", null, CORRELATION_ID));
        JournalEntryResponse retried = service.reverse(TRANSFER_ID, originalEntryId,
                "settlement rejected", null, CORRELATION_ID);

        assertEquals(reversalId, retried.entryId());
        verify(operations, times(2)).prepare(TRANSFER_ID, CORRELATION_ID, "REVERSE",
                reverseCommand.idempotencyKey(), originalEntryId, reverseCommand.requestBody());
        verify(client, times(2)).reverse(reverseCommand, CORRELATION_ID);
        verify(operations).markUnknown(TRANSFER_ID, "REVERSE", "RETRYABLE_NO_EFFECT_422:INSUFFICIENT_FUNDS");
        verify(operations, never()).markRejected(any(), anyString(), anyString());
    }

    private com.fasterxml.jackson.databind.JsonNode transferSnapshot(UUID id) {
        return mapper.createObjectNode()
                .put("transfer_id", id.toString())
                .put("state", "CAPTURED");
    }

    private HoldResponse releasedWithStatus(String status, UUID captureEntryId) {
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        return new HoldResponse(HOLD_ID, UUID.randomUUID(), new Money(2_500_000L, "IRR"),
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
