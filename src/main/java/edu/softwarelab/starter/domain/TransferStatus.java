package edu.softwarelab.starter.domain;

/**
 * Lifecycle states for a Transfer (S3 Payment Orchestration).
 *
 * <p>RISK_MANUAL_REVIEW is a non-financial wait state. Only a verified S4
 * callback may move it to HOLDING (APPROVE) or RISK_REJECTED (REJECT).
 * COMPENSATING means that S3 is executing a financial compensation step.
 */
public enum TransferStatus {
    PENDING,
    RISK_CHECKING,
    RISK_APPROVED,
    RISK_REJECTED,
    RISK_MANUAL_REVIEW,
    HOLDING,
    HOLD_FAILED,
    EXECUTING,
    COMPENSATING,
    SETTLED,
    FAILED,
    REVERSED
}
