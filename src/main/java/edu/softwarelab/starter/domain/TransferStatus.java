package edu.softwarelab.starter.domain;

/**
 * Internal lifecycle states for a transfer.
 *
 * <p>HOLDING means that S3 has durably queued the S2 HoldFunds command.
 * FUNDS_RESERVED is recorded only after S2 confirms HELD. CLEARING means S5
 * has durably accepted the external-transfer command but has not yet been
 * captured in S2. COMPENSATING is non-terminal until S2 confirms release.
 */
public enum TransferStatus {
    PENDING,
    RISK_CHECKING,
    RISK_APPROVED,
    RISK_REJECTED,
    RISK_MANUAL_REVIEW,
    HOLDING,
    HOLD_FAILED,
    FUNDS_RESERVED,
    CLEARING,
    EXECUTING,
    COMPENSATING,
    SETTLED,
    FAILED,
    REVERSED
}
