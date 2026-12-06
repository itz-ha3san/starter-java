package edu.softwarelab.starter.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import com.fasterxml.jackson.databind.ObjectMapper;
import edu.softwarelab.starter.domain.Transfer;
import edu.softwarelab.starter.domain.TransferEvent;
import edu.softwarelab.starter.domain.TransferEventType;
import edu.softwarelab.starter.domain.TransferRepository;
import edu.softwarelab.starter.domain.TransferStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class RiskAssessmentTimeoutServiceTest {

    private TransferRepository repository;
    private RiskAssessmentTimeoutService service;

    @BeforeEach
    void setUp() {
        repository = mock(TransferRepository.class);
        service = new RiskAssessmentTimeoutService(
                repository, new ObjectMapper().findAndRegisterModules(), 10, 24, 50);
    }

    @Test
    void movesTimedOutRiskCheckToManualReviewAndSetsReviewDeadline() {
        OffsetDateTime now = OffsetDateTime.parse("2026-12-06T12:00:00Z");
        Transfer transfer = transfer(TransferStatus.RISK_CHECKING, null, null, 3L);
        when(repository.lockTimedOutRiskChecks(now.minusSeconds(10), 50))
                .thenReturn(List.of(transfer));
        when(repository.lockExpiredManualReviews(now, 50)).thenReturn(List.of());
        when(repository.markRiskAssessmentTimedOut(
                transfer.id(), now.plusHours(24), transfer.version())).thenReturn(true);

        RiskAssessmentTimeoutService.SweepResult result = service.sweepAt(now);

        assertEquals(new RiskAssessmentTimeoutService.SweepResult(1, 0), result);
        verify(repository).markRiskAssessmentTimedOut(
                transfer.id(), now.plusHours(24), 3L);
        verify(repository).saveEvent(any(TransferEvent.class));
        verify(repository).saveEvent(org.mockito.ArgumentMatchers.argThat(event ->
                event.eventType() == TransferEventType.RISK_ASSESSMENT_TIMEOUT
                        && event.payload().contains("RISK_TIMEOUT")
                        && event.payload().contains("RISK_MANUAL_REVIEW")
                        && event.payload().contains("\"financial_action\":\"NONE\"")));
    }

    @Test
    void expiresOverdueReviewAndEmitsOperationalReferralEvent() {
        OffsetDateTime now = OffsetDateTime.parse("2026-12-06T12:00:00Z");
        Transfer transfer = transfer(TransferStatus.RISK_MANUAL_REVIEW,
                UUID.randomUUID(), now.minusMinutes(1), 4L);
        when(repository.lockTimedOutRiskChecks(now.minusSeconds(10), 50))
                .thenReturn(List.of());
        when(repository.lockExpiredManualReviews(now, 50)).thenReturn(List.of(transfer));
        when(repository.markManualReviewExpired(
                transfer.id(), now, transfer.version())).thenReturn(true);

        RiskAssessmentTimeoutService.SweepResult result = service.sweepAt(now);

        assertEquals(new RiskAssessmentTimeoutService.SweepResult(0, 1), result);
        verify(repository).markManualReviewExpired(transfer.id(), now, 4L);
        verify(repository).saveEvent(any(TransferEvent.class));
        verify(repository).saveEvent(org.mockito.ArgumentMatchers.argThat(event ->
                event.eventType() == TransferEventType.RISK_REVIEW_EXPIRED
                        && event.payload().contains("REVIEW_EXPIRED")
                        && event.payload().contains("\"operational_referral_required\":true")
                        && event.payload().contains("\"financial_action\":\"NONE\"")));
    }

    @Test
    void doesNotEmitAuditEventWhenOptimisticUpdateLosesRace() {
        OffsetDateTime now = OffsetDateTime.parse("2026-12-06T12:00:00Z");
        Transfer transfer = transfer(TransferStatus.RISK_CHECKING, null, null, 3L);
        when(repository.lockTimedOutRiskChecks(now.minusSeconds(10), 50))
                .thenReturn(List.of(transfer));
        when(repository.lockExpiredManualReviews(now, 50)).thenReturn(List.of());
        when(repository.markRiskAssessmentTimedOut(
                transfer.id(), now.plusHours(24), transfer.version())).thenReturn(false);

        assertEquals(new RiskAssessmentTimeoutService.SweepResult(0, 0), service.sweepAt(now));
        org.mockito.Mockito.verify(repository, org.mockito.Mockito.never()).saveEvent(any());
    }

    private static Transfer transfer(TransferStatus status, UUID decisionId,
                                     OffsetDateTime deadline, long version) {
        OffsetDateTime created = OffsetDateTime.parse("2026-12-06T11:00:00Z");
        boolean manual = status == TransferStatus.RISK_MANUAL_REVIEW;
        return new Transfer(
                UUID.randomUUID(), "001200456789", "001200987654", null,
                UUID.randomUUID(), UUID.randomUUID(), 1000L, "IRR", status, true,
                "timeout-test", "idem-" + UUID.randomUUID(), UUID.randomUUID(),
                "d".repeat(64), manual ? "REVIEW" : null, null, null,
                created, created, version, null, decisionId,
                manual ? "MANUAL_REVIEW" : null, deadline, null);
    }
}
