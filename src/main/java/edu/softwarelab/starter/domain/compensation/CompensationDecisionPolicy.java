package edu.softwarelab.starter.domain.compensation;

/**
 * Pure domain policy for classifying the next ledger compensation decision.
 *
 * <p>The input is the authoritative ledger state returned by S2 inquiry; it is
 * not the outcome of the last Kafka command. The caller must also reconcile any external S5 side effect before using this
 * S2-only policy. In particular, a command outcome
 * of {@code PENDING} or {@code UNKNOWN} must first be reconciled with S2 and
 * must never be treated as {@code NOT_STARTED}.
 *
 * <p>The state names mirror the proposed {@code LedgerInquiryData} vocabulary
 * in {@code asyncapi/asyncS2.yaml}. S2 approval of that proposed inquiry
 * contract is required before this policy is wired into the production Saga.
 */
public final class CompensationDecisionPolicy {

    private CompensationDecisionPolicy() {
    }

    /**
     * S2's durable ledger state for one S3 transfer.
     *
     * <p>{@code UNKNOWN} means S2 cannot currently establish a safe state. It
     * is not a synonym for {@code NOT_STARTED}.
     */
    public enum LedgerState {
        NOT_STARTED,
        HELD,
        INTERNAL_TRANSFERRED,
        CAPTURED,
        RELEASED,
        REVERSED,
        UNKNOWN
    }

    /** Next safe classification for the S3 Saga driver; this enum does not publish commands. */
    public enum Action {
        /** There is no outstanding ledger effect to compensate. */
        NO_LEDGER_COMPENSATION,
        /** An active, unconsumed hold exists; release that hold. */
        RELEASE_HOLD,
        /** A financial posting/transfer exists; require the approved reversal path, never release it. */
        REVERSAL_REQUIRED,
        /** Keep the transfer compensating and reconcile again; do not mutate money. */
        RETRY_INQUIRY
    }

    /**
     * Selects the next safe action from an authoritative S2 ledger state.
     *
     * @param state authoritative S2 ledger state; must not be {@code null}
     * @return the next safe action; never returns a money mutation for UNKNOWN
     */
    public static Action decide(LedgerState state) {
        if (state == null) {
            throw new IllegalArgumentException("Authoritative ledger state is required");
        }

        return switch (state) {
            case NOT_STARTED, RELEASED, REVERSED -> Action.NO_LEDGER_COMPENSATION;
            case HELD -> Action.RELEASE_HOLD;
            case INTERNAL_TRANSFERRED, CAPTURED -> Action.REVERSAL_REQUIRED;
            case UNKNOWN -> Action.RETRY_INQUIRY;
        };
    }
}
