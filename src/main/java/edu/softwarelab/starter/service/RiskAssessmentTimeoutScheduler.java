package edu.softwarelab.starter.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Periodically applies S4 risk-check and manual-review deadlines. */
@Component
public class RiskAssessmentTimeoutScheduler {
    private static final Logger log = LoggerFactory.getLogger(RiskAssessmentTimeoutScheduler.class);

    private final RiskAssessmentTimeoutService timeoutService;

    public RiskAssessmentTimeoutScheduler(RiskAssessmentTimeoutService timeoutService) {
        this.timeoutService = timeoutService;
    }

    @Scheduled(fixedDelayString = "${s3.risk-assessment.timeout-poll-interval-ms:1000}")
    public void sweep() {
        try {
            RiskAssessmentTimeoutService.SweepResult result = timeoutService.sweep();
            if (result.timedOutRiskChecks() > 0 || result.expiredManualReviews() > 0) {
                log.warn("risk_deadline_sweep timed_out={} expired_reviews={}",
                        result.timedOutRiskChecks(), result.expiredManualReviews());
            }
        } catch (RuntimeException ex) {
            log.error("risk_deadline_sweep failed", ex);
        }
    }
}
