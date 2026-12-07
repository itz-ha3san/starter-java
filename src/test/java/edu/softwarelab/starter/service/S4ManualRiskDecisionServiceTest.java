package edu.softwarelab.starter.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.security.MessageDigest;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import com.fasterxml.jackson.databind.ObjectMapper;
import edu.softwarelab.starter.api.S4ManualRiskDecisionRequest;
import edu.softwarelab.starter.domain.ReviewDecisionRecord;
import edu.softwarelab.starter.domain.Transfer;
import edu.softwarelab.starter.domain.TransferRepository;
import edu.softwarelab.starter.domain.TransferStatus;
import edu.softwarelab.starter.integration.s1.S1TransferRecheckService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class S4ManualRiskDecisionServiceTest {

    private static final UUID TRANSFER_ID =
            UUID.fromString("0192f5a0-7c1e-7d3a-9b2f-3c4d5e6f7a8b");
    private static final UUID INITIAL_DECISION_ID =
            UUID.fromString("0192f5a0-8a11-7b6c-8e4d-1a2b3c4d5e6f");
    private static final UUID DELIVERY_ID =
            UUID.fromString("0192f5a0-7777-7aaa-8bbb-0123456789ab");
    private static final String CORRELATION_ID = "f18c2e22-80c8-4e1f-bc73-1ccfc21d1c9f";

    private TransferRepository repository;
    private ObjectMapper mapper;
    private S4ManualRiskDecisionService service;
    private S1TransferRecheckService recheckService;

    @BeforeEach
    void setUp() {
        repository = mock(TransferRepository.class);
        mapper = new ObjectMapper().findAndRegisterModules();
        recheckService = mock(S1TransferRecheckService.class);
        when(recheckService.revalidate(any(), anyString()))
                .thenReturn(S1TransferRecheckService.RevalidationResult.skipped());
        S4ManualRiskDecisionTransactionService transactionService =
                new S4ManualRiskDecisionTransactionService(repository, mapper);
        service = new S4ManualRiskDecisionService(repository, recheckService, transactionService);
        when(repository.findReviewDecisionByDeliveryId(any())).thenReturn(Optional.empty());
        when(repository.findReviewDecisionByDecisionId(any())).thenReturn(Optional.empty());
    }

    @Test
    void appliesApprovedHumanDecisionOnceAndMovesOnlyToHolding() {
        Transfer transfer = waitingTransfer(
                TransferStatus.RISK_MANUAL_REVIEW, INITIAL_DECISION_ID,
                OffsetDateTime.now(ZoneOffset.UTC).plusHours(2));
        when(repository.findById(TRANSFER_ID)).thenReturn(Optional.of(transfer));
        when(repository.findByIdForUpdate(TRANSFER_ID)).thenReturn(Optional.of(transfer));
        when(repository.updateStatus(TRANSFER_ID, TransferStatus.RISK_APPROVED, 4L)).thenReturn(true);

        var outcome = service.receive(
                TRANSFER_ID, DELIVERY_ID, request(INITIAL_DECISION_ID, "APPROVE"),
                CORRELATION_ID);

        assertEquals(S4ManualRiskDecisionService.Outcome.APPLIED, outcome);
        verify(repository).saveReviewDecision(argThat(record ->
                record.deliveryId().equals(DELIVERY_ID)
                        && record.decisionId().equals(INITIAL_DECISION_ID)
                        && record.applicationStatus().equals("APPLIED")));
        verify(repository).updateStatus(TRANSFER_ID, TransferStatus.RISK_APPROVED, 4L);
        verify(repository).saveEvent(argThat(event ->
                event.eventType().name().equals("RISK_REVIEW_DECISION_RECEIVED")));
    }

    @Test
    void appliesRejectedHumanDecisionWithoutStartingFinancialFlow() {
        Transfer transfer = waitingTransfer(
                TransferStatus.RISK_MANUAL_REVIEW, INITIAL_DECISION_ID,
                OffsetDateTime.now(ZoneOffset.UTC).plusHours(2));
        when(repository.findById(TRANSFER_ID)).thenReturn(Optional.of(transfer));
        when(repository.findByIdForUpdate(TRANSFER_ID)).thenReturn(Optional.of(transfer));
        when(repository.updateStatus(TRANSFER_ID, TransferStatus.RISK_REJECTED, 4L)).thenReturn(true);

        var outcome = service.receive(
                TRANSFER_ID, DELIVERY_ID, request(INITIAL_DECISION_ID, "REJECT"),
                CORRELATION_ID);

        assertEquals(S4ManualRiskDecisionService.Outcome.APPLIED, outcome);
        verify(repository).updateStatus(TRANSFER_ID, TransferStatus.RISK_REJECTED, 4L);
    }

    @Test
    void duplicateDeliveryWithSameBodyIsNoOp() throws Exception {
        var request = request(INITIAL_DECISION_ID, "APPROVE");
        String hash = fingerprint(request);
        ReviewDecisionRecord persisted = new ReviewDecisionRecord(
                DELIVERY_ID, INITIAL_DECISION_ID, TRANSFER_ID, "APPROVE",
                request.evaluatedAt(), mapper.writeValueAsString(request.reasons()),
                hash, "APPLIED", OffsetDateTime.now(ZoneOffset.UTC));
        when(repository.findReviewDecisionByDeliveryId(DELIVERY_ID))
                .thenReturn(Optional.of(persisted));

        var outcome = service.receive(TRANSFER_ID, DELIVERY_ID, request, CORRELATION_ID);

        assertEquals(S4ManualRiskDecisionService.Outcome.DUPLICATE, outcome);
        verify(repository, never()).findByIdForUpdate(any());
        verify(repository, never()).updateStatus(any(), any(), anyLong());
    }

    @Test
    void reusingDeliveryIdWithDifferentBodyIsConflict() throws Exception {
        var original = request(INITIAL_DECISION_ID, "APPROVE");
        ReviewDecisionRecord persisted = new ReviewDecisionRecord(
                DELIVERY_ID, INITIAL_DECISION_ID, TRANSFER_ID, "APPROVE",
                original.evaluatedAt(), mapper.writeValueAsString(original.reasons()),
                fingerprint(original), "APPLIED", OffsetDateTime.now(ZoneOffset.UTC));
        when(repository.findReviewDecisionByDeliveryId(DELIVERY_ID))
                .thenReturn(Optional.of(persisted));

        var changed = request(INITIAL_DECISION_ID, "REJECT");
        assertThrows(S4ManualRiskDecisionService.IdempotencyKeyReusedException.class,
                () -> service.receive(TRANSFER_ID, DELIVERY_ID, changed, CORRELATION_ID));
        verify(repository, never()).findByIdForUpdate(any());
    }

    @Test
    void storesLateDecisionForAuditButNeverRevivesTransfer() {
        Transfer transfer = waitingTransfer(
                TransferStatus.RISK_MANUAL_REVIEW, INITIAL_DECISION_ID,
                OffsetDateTime.now(ZoneOffset.UTC).minusMinutes(1));
        when(repository.findById(TRANSFER_ID)).thenReturn(Optional.of(transfer));
        when(repository.findByIdForUpdate(TRANSFER_ID)).thenReturn(Optional.of(transfer));

        var outcome = service.receive(
                TRANSFER_ID, DELIVERY_ID, request(INITIAL_DECISION_ID, "APPROVE"),
                CORRELATION_ID);

        assertEquals(S4ManualRiskDecisionService.Outcome.LATE, outcome);
        verify(repository).saveReviewDecision(argThat(record ->
                record.applicationStatus().equals("LATE")));
        verify(repository, never()).updateStatus(any(), any(), anyLong());
    }

    @Test
    void retriesRatherThanPoisoningDeliveryWhenInitialS4ResultIsNotCommittedYet() {
        Transfer transfer = waitingTransfer(
                TransferStatus.RISK_CHECKING, null,
                OffsetDateTime.now(ZoneOffset.UTC).plusHours(2));
        when(repository.findById(TRANSFER_ID)).thenReturn(Optional.of(transfer));
        when(repository.findByIdForUpdate(TRANSFER_ID)).thenReturn(Optional.of(transfer));

        var outcome = service.receive(
                TRANSFER_ID, DELIVERY_ID, request(INITIAL_DECISION_ID, "APPROVE"),
                CORRELATION_ID);

        assertEquals(S4ManualRiskDecisionService.Outcome.NOT_READY, outcome);
        verify(repository, never()).saveReviewDecision(any());
        verify(repository, never()).updateStatus(any(), any(), anyLong());
    }

    @Test
    void rejectsDecisionForAnotherInitialAssessment() {
        UUID otherDecision = UUID.fromString("0192f5a0-1111-7aaa-8bbb-0123456789ab");
        Transfer transfer = waitingTransfer(
                TransferStatus.RISK_MANUAL_REVIEW, INITIAL_DECISION_ID,
                OffsetDateTime.now(ZoneOffset.UTC).plusHours(2));
        when(repository.findById(TRANSFER_ID)).thenReturn(Optional.of(transfer));
        when(repository.findByIdForUpdate(TRANSFER_ID)).thenReturn(Optional.of(transfer));

        var outcome = service.receive(
                TRANSFER_ID, DELIVERY_ID, request(otherDecision, "APPROVE"),
                CORRELATION_ID);

        assertEquals(S4ManualRiskDecisionService.Outcome.CONFLICT, outcome);
        verify(repository).saveReviewDecision(argThat(record ->
                record.applicationStatus().equals("CONFLICT")));
        verify(repository, never()).updateStatus(any(), any(), anyLong());
    }

    @Test
    void sameDecisionWithDifferentDeliveryIdIsStillIdempotent() throws Exception {
        var originalRequest = request(INITIAL_DECISION_ID, "APPROVE");
        ReviewDecisionRecord persisted = new ReviewDecisionRecord(
                DELIVERY_ID, INITIAL_DECISION_ID, TRANSFER_ID, "APPROVE",
                originalRequest.evaluatedAt(), mapper.writeValueAsString(originalRequest.reasons()),
                fingerprint(originalRequest), "APPLIED", OffsetDateTime.now(ZoneOffset.UTC));
        UUID retryDeliveryId = UUID.fromString("0192f5a0-8888-7aaa-8bbb-0123456789ab");
        when(repository.findReviewDecisionByDecisionId(INITIAL_DECISION_ID))
                .thenReturn(Optional.of(persisted));

        var outcome = service.receive(
                TRANSFER_ID, retryDeliveryId, originalRequest, CORRELATION_ID);

        assertEquals(S4ManualRiskDecisionService.Outcome.DUPLICATE, outcome);
        verify(repository, never()).findById(any());
        verify(repository, never()).findByIdForUpdate(any());
        verify(repository, never()).saveReviewDecision(any());
        verify(repository, never()).updateStatus(any(), any(), anyLong());
        verifyNoInteractions(recheckService);
    }

    @Test
    void reusedDecisionIdWithDifferentPayloadIsAuditedAsConflict() throws Exception {
        var originalRequest = request(INITIAL_DECISION_ID, "APPROVE");
        ReviewDecisionRecord persisted = new ReviewDecisionRecord(
                DELIVERY_ID, INITIAL_DECISION_ID, TRANSFER_ID, "APPROVE",
                originalRequest.evaluatedAt(), mapper.writeValueAsString(originalRequest.reasons()),
                fingerprint(originalRequest), "APPLIED", OffsetDateTime.now(ZoneOffset.UTC));
        Transfer transfer = waitingTransfer(
                TransferStatus.RISK_MANUAL_REVIEW, INITIAL_DECISION_ID,
                OffsetDateTime.now(ZoneOffset.UTC).plusHours(2));
        when(repository.findReviewDecisionByDecisionId(INITIAL_DECISION_ID))
                .thenReturn(Optional.of(persisted));
        when(repository.findById(TRANSFER_ID)).thenReturn(Optional.of(transfer));
        when(repository.findByIdForUpdate(TRANSFER_ID)).thenReturn(Optional.of(transfer));

        var contradictory = new S4ManualRiskDecisionRequest(
                INITIAL_DECISION_ID, TRANSFER_ID, "REJECT", originalRequest.evaluatedAt(),
                originalRequest.reasons());
        UUID retryDeliveryId = UUID.fromString("0192f5a0-9998-7aaa-8bbb-0123456789ab");

        var outcome = service.receive(
                TRANSFER_ID, retryDeliveryId, contradictory, CORRELATION_ID);

        assertEquals(S4ManualRiskDecisionService.Outcome.CONFLICT, outcome);
        verify(repository).saveReviewDecision(argThat(record ->
                record.deliveryId().equals(retryDeliveryId)
                        && record.applicationStatus().equals("CONFLICT")));
        verify(repository).saveEvent(argThat(event ->
                event.eventType().name().equals("RISK_REVIEW_DECISION_CONFLICT")
                        && event.payload().contains("DECISION_ID_REUSED")));
        verify(repository, never()).updateStatus(any(), any(), anyLong());
        verifyNoInteractions(recheckService);
    }

    @Test
    void decisionTimestampAfterDeadlineIsLateEvenWhenCallbackArrivesBeforeDeadline() {
        OffsetDateTime deadline = OffsetDateTime.now(ZoneOffset.UTC).plusHours(2);
        Transfer transfer = waitingTransfer(
                TransferStatus.RISK_MANUAL_REVIEW, INITIAL_DECISION_ID, deadline);
        when(repository.findById(TRANSFER_ID)).thenReturn(Optional.of(transfer));
        when(repository.findByIdForUpdate(TRANSFER_ID)).thenReturn(Optional.of(transfer));
        var lateRequest = new S4ManualRiskDecisionRequest(
                INITIAL_DECISION_ID, TRANSFER_ID, "APPROVE", deadline.plusSeconds(1),
                List.of(new S4ManualRiskDecisionRequest.DecisionReason(
                        "MANUAL_APPROVE", "Decision was made after deadline", null, null)));

        var outcome = service.receive(
                TRANSFER_ID, DELIVERY_ID, lateRequest, CORRELATION_ID);

        assertEquals(S4ManualRiskDecisionService.Outcome.LATE, outcome);
        verify(repository).saveReviewDecision(argThat(record ->
                record.applicationStatus().equals("LATE")));
        verify(repository, never()).updateStatus(any(), any(), anyLong());
        verifyNoInteractions(recheckService);
    }

    @Test
    void missingReviewDeadlineFailsClosedAndDoesNotApplyDecision() {
        Transfer transfer = waitingTransfer(
                TransferStatus.RISK_MANUAL_REVIEW, INITIAL_DECISION_ID, null);
        when(repository.findById(TRANSFER_ID)).thenReturn(Optional.of(transfer));
        when(repository.findByIdForUpdate(TRANSFER_ID)).thenReturn(Optional.of(transfer));

        var outcome = service.receive(
                TRANSFER_ID, DELIVERY_ID, request(INITIAL_DECISION_ID, "APPROVE"), CORRELATION_ID);

        assertEquals(S4ManualRiskDecisionService.Outcome.CONFLICT, outcome);
        verify(repository).saveReviewDecision(argThat(record ->
                record.applicationStatus().equals("CONFLICT")));
        verify(repository).saveEvent(argThat(event ->
                event.eventType().name().equals("RISK_REVIEW_DECISION_CONFLICT")
                        && event.payload().contains("REVIEW_DEADLINE_MISSING")));
        verify(repository, never()).updateStatus(any(), any(), anyLong());
        verifyNoInteractions(recheckService);
    }

    @Test
    void pathAndBodyTransactionMismatchIsRejectedBeforeRepositoryAccess() {
        UUID otherTransaction = UUID.fromString("0192f5a0-aaaa-7aaa-8bbb-0123456789ab");
        var mismatched = new S4ManualRiskDecisionRequest(
                INITIAL_DECISION_ID, otherTransaction, "APPROVE",
                OffsetDateTime.now(ZoneOffset.UTC),
                List.of(new S4ManualRiskDecisionRequest.DecisionReason(
                        "MANUAL_APPROVE", "Mismatched transaction", null, null)));

        assertThrows(IllegalArgumentException.class, () -> service.receive(
                TRANSFER_ID, DELIVERY_ID, mismatched, CORRELATION_ID));

        verifyNoInteractions(repository, recheckService);
    }

    @Test
    void missingOrUnsupportedDecisionIsRejectedBeforeRepositoryAccess() {
        var missingDecision = new S4ManualRiskDecisionRequest(
                INITIAL_DECISION_ID, TRANSFER_ID, null, OffsetDateTime.now(ZoneOffset.UTC),
                List.of(new S4ManualRiskDecisionRequest.DecisionReason(
                        "MANUAL_APPROVE", "Missing decision", null, null)));
        var unsupportedDecision = new S4ManualRiskDecisionRequest(
                INITIAL_DECISION_ID, TRANSFER_ID, "MANUAL", OffsetDateTime.now(ZoneOffset.UTC),
                List.of(new S4ManualRiskDecisionRequest.DecisionReason(
                        "MANUAL_APPROVE", "Unsupported decision", null, null)));

        assertThrows(IllegalArgumentException.class, () -> service.receive(
                TRANSFER_ID, DELIVERY_ID, missingDecision, CORRELATION_ID));
        assertThrows(IllegalArgumentException.class, () -> service.receive(
                TRANSFER_ID, DELIVERY_ID, unsupportedDecision, CORRELATION_ID));

        verifyNoInteractions(repository, recheckService);
    }

    @Test
    void approvedHumanDecisionIsRejectedWhenS1RevalidationReportsAnInactiveOrOverLimitAccount() {
        UUID ownerId = UUID.fromString("0192f5a0-9999-7aaa-8bbb-0123456789ab");
        Transfer transfer = waitingTransferWithOwner(
                TransferStatus.RISK_MANUAL_REVIEW, INITIAL_DECISION_ID,
                OffsetDateTime.now(ZoneOffset.UTC).plusHours(2), ownerId);
        when(repository.findById(TRANSFER_ID)).thenReturn(Optional.of(transfer));
        when(repository.findByIdForUpdate(TRANSFER_ID)).thenReturn(Optional.of(transfer));
        when(recheckService.revalidate(transfer, CORRELATION_ID))
                .thenReturn(S1TransferRecheckService.RevalidationResult.denied(
                        "TRANSFER_LIMIT_EXCEEDED", OffsetDateTime.now(ZoneOffset.UTC)));
        when(repository.updateStatus(TRANSFER_ID, TransferStatus.RISK_REJECTED, 4L)).thenReturn(true);

        var outcome = service.receive(
                TRANSFER_ID, DELIVERY_ID, request(INITIAL_DECISION_ID, "APPROVE"), CORRELATION_ID);

        assertEquals(S4ManualRiskDecisionService.Outcome.APPLIED, outcome);
        verify(repository).updateStatus(TRANSFER_ID, TransferStatus.RISK_REJECTED, 4L);
        verify(repository, never()).updateStatus(TRANSFER_ID, TransferStatus.RISK_APPROVED, 4L);
        verify(repository).saveEvent(argThat(event ->
                event.eventType().name().equals("S1_TRANSFER_REVALIDATION_REJECTED")
                        && event.payload().contains("TRANSFER_LIMIT_EXCEEDED")
                        && event.payload().contains("\"financial_action\":\"NONE\"")));
        verify(repository).saveReviewDecision(argThat(record ->
                record.applicationStatus().equals("APPLIED")));
    }

    @Test
    void S1RevalidationOutageDoesNotRecordOrApplyTheS4Decision() {
        UUID ownerId = UUID.fromString("0192f5a0-9999-7aaa-8bbb-0123456789ab");
        Transfer transfer = waitingTransferWithOwner(
                TransferStatus.RISK_MANUAL_REVIEW, INITIAL_DECISION_ID,
                OffsetDateTime.now(ZoneOffset.UTC).plusHours(2), ownerId);
        when(repository.findById(TRANSFER_ID)).thenReturn(Optional.of(transfer));
        when(recheckService.revalidate(transfer, CORRELATION_ID))
                .thenThrow(new edu.softwarelab.starter.integration.s1.S1TransferRecheckClient.ServiceUnavailableException(
                        "S1 temporarily unavailable"));

        assertThrows(edu.softwarelab.starter.integration.s1.S1TransferRecheckClient.ServiceUnavailableException.class,
                () -> service.receive(
                        TRANSFER_ID, DELIVERY_ID, request(INITIAL_DECISION_ID, "APPROVE"), CORRELATION_ID));

        verify(repository, never()).findByIdForUpdate(any());
        verify(repository, never()).saveReviewDecision(any());
        verify(repository, never()).updateStatus(any(), any(), anyLong());
    }

    @Test
    void transferVersionChangeDuringRemoteRecheckIsRetriedWithoutApplyingDecision() {
        UUID ownerId = UUID.fromString("0192f5a0-9999-7aaa-8bbb-0123456789ab");
        Transfer snapshot = waitingTransferWithOwner(
                TransferStatus.RISK_MANUAL_REVIEW, INITIAL_DECISION_ID,
                OffsetDateTime.now(ZoneOffset.UTC).plusHours(2), ownerId);
        Transfer concurrentlyChanged = waitingTransferWithOwner(
                TransferStatus.RISK_MANUAL_REVIEW, INITIAL_DECISION_ID,
                OffsetDateTime.now(ZoneOffset.UTC).plusHours(2), ownerId);
        concurrentlyChanged = withVersion(concurrentlyChanged, 5L);
        when(repository.findById(TRANSFER_ID)).thenReturn(Optional.of(snapshot));
        when(repository.findByIdForUpdate(TRANSFER_ID)).thenReturn(Optional.of(concurrentlyChanged));
        when(recheckService.revalidate(snapshot, CORRELATION_ID))
                .thenReturn(S1TransferRecheckService.RevalidationResult.approved(
                        OffsetDateTime.now(ZoneOffset.UTC)));

        var outcome = service.receive(
                TRANSFER_ID, DELIVERY_ID, request(INITIAL_DECISION_ID, "APPROVE"), CORRELATION_ID);

        assertEquals(S4ManualRiskDecisionService.Outcome.NOT_READY, outcome);
        verify(repository, never()).saveReviewDecision(any());
        verify(repository, never()).updateStatus(any(), any(), anyLong());
    }

    @Test
    void missingProductionRevalidationConfigurationFailsClosed() {
        UUID ownerId = UUID.fromString("0192f5a0-9999-7aaa-8bbb-0123456789ab");
        Transfer transfer = waitingTransferWithOwner(
                TransferStatus.RISK_MANUAL_REVIEW, INITIAL_DECISION_ID,
                OffsetDateTime.now(ZoneOffset.UTC).plusHours(2), ownerId);
        when(repository.findById(TRANSFER_ID)).thenReturn(Optional.of(transfer));
        when(recheckService.revalidate(transfer, CORRELATION_ID))
                .thenThrow(new S1TransferRecheckService.ConfigurationException());

        assertThrows(S1TransferRecheckService.ConfigurationException.class,
                () -> service.receive(
                        TRANSFER_ID, DELIVERY_ID, request(INITIAL_DECISION_ID, "APPROVE"), CORRELATION_ID));

        verify(repository, never()).findByIdForUpdate(any());
        verify(repository, never()).saveReviewDecision(any());
    }

    private static Transfer waitingTransferWithOwner(TransferStatus status, UUID riskDecisionId,
                                                      OffsetDateTime deadline, UUID ownerId) {
        Transfer original = waitingTransfer(status, riskDecisionId, deadline);
        return new Transfer(original.id(), original.sourceAccountNumber(), original.destAccountNumber(),
                original.destIban(), original.sourceAccountId(), original.destAccountId(),
                original.amount(), original.currency(), original.status(), original.isInternal(),
                original.description(), original.idempotencyKey(), original.correlationId(),
                original.requestHash(), original.riskDecision(), original.riskScore(), original.externalReference(),
                original.createdAt(), original.updatedAt(), original.version(), ownerId,
                original.riskDecisionId(), original.reviewReason(), original.reviewDeadlineAt(),
                original.failureReason());
    }

    private static Transfer withVersion(Transfer original, long version) {
        return new Transfer(original.id(), original.sourceAccountNumber(), original.destAccountNumber(),
                original.destIban(), original.sourceAccountId(), original.destAccountId(),
                original.amount(), original.currency(), original.status(), original.isInternal(),
                original.description(), original.idempotencyKey(), original.correlationId(),
                original.requestHash(), original.riskDecision(), original.riskScore(), original.externalReference(),
                original.createdAt(), original.updatedAt(), version, original.ownerId(),
                original.riskDecisionId(), original.reviewReason(), original.reviewDeadlineAt(),
                original.failureReason());
    }

    private static Transfer waitingTransfer(TransferStatus status, UUID riskDecisionId,
                                            OffsetDateTime deadline) {
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC).minusMinutes(5);
        return new Transfer(
                TRANSFER_ID,
                "001200456789",
                "001200987654",
                null,
                UUID.fromString("0192f5a0-5555-7aaa-8bbb-0123456789ab"),
                UUID.fromString("0192f5a0-6666-7ccc-8ddd-0123456789ab"),
                250_000L,
                "IRR",
                status,
                true,
                "test",
                "idem-test",
                UUID.fromString(CORRELATION_ID),
                "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                riskDecisionId == null ? null : "REVIEW",
                null,
                null,
                now,
                now,
                4L,
                null,
                riskDecisionId,
                "MANUAL_REVIEW",
                deadline,
                null
        );
    }

    private static S4ManualRiskDecisionRequest request(UUID decisionId, String decision) {
        return new S4ManualRiskDecisionRequest(
                decisionId,
                TRANSFER_ID,
                decision,
                OffsetDateTime.now(ZoneOffset.UTC),
                List.of(new S4ManualRiskDecisionRequest.DecisionReason(
                        "MANUAL_" + decision, "Operator final decision", null, null)));
    }

    private String fingerprint(S4ManualRiskDecisionRequest request) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(mapper.writeValueAsBytes(request)));
    }
}
