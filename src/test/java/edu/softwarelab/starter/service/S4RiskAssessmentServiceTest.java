package edu.softwarelab.starter.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import com.fasterxml.jackson.databind.ObjectMapper;
import edu.softwarelab.starter.domain.Transfer;
import edu.softwarelab.starter.domain.TransferEvent;
import edu.softwarelab.starter.domain.TransferRepository;
import edu.softwarelab.starter.domain.TransferStatus;
import edu.softwarelab.starter.integration.s4.S4RiskAssessmentClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class S4RiskAssessmentServiceTest {

    private static final UUID TRANSFER_ID =
            UUID.fromString("0192f5a0-7c1e-7d3a-9b2f-3c4d5e6f7a8b");
    private static final UUID DECISION_ID =
            UUID.fromString("0192f5a0-8a11-7b6c-8e4d-1a2b3c4d5e6f");

    private TransferRepository repository;
    private S4RiskAssessmentService service;

    @BeforeEach
    void setUp() {
        repository = mock(TransferRepository.class);
        service = new S4RiskAssessmentService(repository,
                new ObjectMapper().findAndRegisterModules(), 24L);
    }

    @Test
    void mapsInitialApproveToRiskApprovedAndStoresImmutableDecisionId() {
        Transfer transfer = transfer(TransferStatus.RISK_CHECKING, null);
        when(repository.findByIdForUpdate(TRANSFER_ID)).thenReturn(Optional.of(transfer));
        when(repository.updateInitialRiskAssessment(
                any(UUID.class), any(UUID.class), eq("APPROVE"),
                any(TransferStatus.class), nullable(String.class),
                nullable(OffsetDateTime.class), anyLong()))
                .thenReturn(true);

        service.applyInitialAssessment(assessment("APPROVE"));

        verify(repository).updateInitialRiskAssessment(
                TRANSFER_ID, DECISION_ID, "APPROVE",
                TransferStatus.RISK_APPROVED, "NO_RULE_MATCHED", null, 3L);
        verify(repository).saveEvent(any(TransferEvent.class));
    }

    @Test
    void mapsInitialRejectToRiskRejected() {
        Transfer transfer = transfer(TransferStatus.RISK_CHECKING, null);
        when(repository.findByIdForUpdate(TRANSFER_ID)).thenReturn(Optional.of(transfer));
        when(repository.updateInitialRiskAssessment(
                eq(TRANSFER_ID), eq(DECISION_ID), eq("REJECT"),
                eq(TransferStatus.RISK_REJECTED), anyString(), isNull(), eq(3L)))
                .thenReturn(true);

        service.applyInitialAssessment(assessment("REJECT"));

        verify(repository).updateInitialRiskAssessment(
                TRANSFER_ID, DECISION_ID, "REJECT",
                TransferStatus.RISK_REJECTED, "NO_RULE_MATCHED", null, 3L);
    }

    @Test
    void mapsInitialReviewToManualReviewWithS3OwnedDeadline() {
        Transfer transfer = transfer(TransferStatus.RISK_CHECKING, null);
        when(repository.findByIdForUpdate(TRANSFER_ID)).thenReturn(Optional.of(transfer));
        when(repository.updateInitialRiskAssessment(
                eq(TRANSFER_ID), eq(DECISION_ID), eq("REVIEW"),
                eq(TransferStatus.RISK_MANUAL_REVIEW), eq("NO_RULE_MATCHED"),
                any(OffsetDateTime.class), eq(3L))).thenReturn(true);

        service.applyInitialAssessment(assessment("REVIEW"));

        verify(repository).updateInitialRiskAssessment(
                eq(TRANSFER_ID), eq(DECISION_ID), eq("REVIEW"),
                eq(TransferStatus.RISK_MANUAL_REVIEW), eq("NO_RULE_MATCHED"),
                argThat(deadline -> deadline.isAfter(OffsetDateTime.now(ZoneOffset.UTC).plusHours(23))),
                eq(3L));
    }

    @Test
    void repeatedSameInitialDecisionIsNoOp() {
        Transfer transfer = transfer(TransferStatus.RISK_MANUAL_REVIEW, DECISION_ID);
        when(repository.findByIdForUpdate(TRANSFER_ID)).thenReturn(Optional.of(transfer));

        service.applyInitialAssessment(assessment("REVIEW"));

        verify(repository, never()).updateInitialRiskAssessment(
                any(), any(), anyString(), any(), any(), any(), anyLong());
    }

    @Test
    void lateInitialResultCannotReviveTransferAlreadyMovedPastRiskChecking() {
        Transfer transfer = transfer(TransferStatus.FAILED, null);
        when(repository.findByIdForUpdate(TRANSFER_ID)).thenReturn(Optional.of(transfer));

        service.applyInitialAssessment(assessment("APPROVE"));

        verify(repository, never()).updateInitialRiskAssessment(
                any(), any(), anyString(), any(), any(), any(), anyLong());
        verify(repository).saveEvent(argThat(event ->
                event.eventType().name().equals("RISK_ASSESSED")
                        && event.payload().contains("LATE_IGNORED")));
    }

    private static Transfer transfer(TransferStatus status, UUID decisionId) {
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        return new Transfer(
                TRANSFER_ID, "001200456789", "001200987654", null,
                UUID.fromString("0192f5a0-5555-7aaa-8bbb-0123456789ab"),
                UUID.fromString("0192f5a0-6666-7ccc-8ddd-0123456789cd"),
                250000L, "IRR", status, true, "test", "idem", UUID.randomUUID(),
                "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                decisionId == null ? null : "REVIEW", null, null, now, now, 3L,
                null, decisionId, null, null, null);
    }

    private static S4RiskAssessmentClient.RiskAssessment assessment(String decision) {
        return new S4RiskAssessmentClient.RiskAssessment(
                DECISION_ID,
                TRANSFER_ID,
                decision,
                OffsetDateTime.now(ZoneOffset.UTC),
                List.of(new S4RiskAssessmentClient.DecisionReason(
                        "NO_RULE_MATCHED", "No blocking rule matched", null, null)));
    }
}
