package edu.softwarelab.starter.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.*;

import java.time.OffsetDateTime;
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
                repository, new ObjectMapper().findAndRegisterModules(), 10, 50);
    }

    @Test
    void observesTimedOutS4RequestWithoutCreatingManualReviewOrChangingTransferState() {
        OffsetDateTime now = OffsetDateTime.parse("2026-12-06T12:00:00Z");
        Transfer transfer = transfer(TransferStatus.RISK_CHECKING, null, null, 3L);
        when(repository.lockTimedOutRiskChecks(now.minusSeconds(10), 50))
                .thenReturn(List.of(transfer));
        when(repository.lockExpiredManualReviews(now, 50)).thenReturn(List.of());

        RiskAssessmentTimeoutService.SweepResult result = service.sweepAt(now);

        assertEquals(new RiskAssessmentTimeoutService.SweepResult(1, 0), result);
        assertEquals(TransferStatus.RISK_CHECKING, transfer.status(),
                "a transport timeout is UNKNOWN and must not become an S4 human-review decision");
        verify(repository, never()).markManualReviewExpired(any(), any(), anyLong());
        verify(repository).saveEvent(org.mockito.ArgumentMatchers.argThat(event ->
                event.eventType() == TransferEventType.RISK_ASSESSMENT_TIMEOUT
                        && event.payload().contains("S4_ASSESSMENT_TIMEOUT_NO_RESPONSE")
                        && event.payload().contains("\"next_status\":\"RISK_CHECKING\"")
                        && event.payload().contains("\"review_created\":false")
                        && event.payload().contains("RETRY_OUTBOX_WITH_SAME_IDEMPOTENCY_KEY")
                        && event.payload().contains("\"financial_action\":\"NONE\"")));
    }

    @Test
    void recordsOneTimeoutObservationAndDoesNotEmitItAgainOnSubsequentSweeps() {
        OffsetDateTime now = OffsetDateTime.parse("2026-12-06T12:00:00Z");
        Transfer transfer = transfer(TransferStatus.RISK_CHECKING, null, null, 3L);
        when(repository.lockTimedOutRiskChecks(now.minusSeconds(10), 50))
                .thenReturn(List.of(transfer), List.of());
        when(repository.lockExpiredManualReviews(now, 50)).thenReturn(List.of());

        assertEquals(new RiskAssessmentTimeoutService.SweepResult(1, 0), service.sweepAt(now));
        assertEquals(new RiskAssessmentTimeoutService.SweepResult(0, 0), service.sweepAt(now));

        verify(repository, times(2)).lockTimedOutRiskChecks(now.minusSeconds(10), 50);
        verify(repository, times(1)).saveEvent(any(TransferEvent.class));
    }

    @Test
    void expiresOnlyExplicitS4ManualReviewAndEmitsOperationalReferralEvent() {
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
        verify(repository).saveEvent(org.mockito.ArgumentMatchers.argThat(event ->
                event.eventType() == TransferEventType.RISK_REVIEW_EXPIRED
                        && event.payload().contains("REVIEW_EXPIRED")
                        && event.payload().contains("\"operational_referral_required\":true")
                        && event.payload().contains("\"financial_action\":\"NONE\"")));
    }

    @Test
    void doesNotExpireAReviewBeforeItsDeadline() {
        OffsetDateTime now = OffsetDateTime.parse("2026-12-06T12:00:00Z");
        when(repository.lockTimedOutRiskChecks(now.minusSeconds(10), 50))
                .thenReturn(List.of());
        when(repository.lockExpiredManualReviews(now, 50)).thenReturn(List.of());

        assertEquals(new RiskAssessmentTimeoutService.SweepResult(0, 0), service.sweepAt(now));
        verify(repository, never()).markManualReviewExpired(any(), any(), anyLong());
        verify(repository, never()).saveEvent(any(TransferEvent.class));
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
