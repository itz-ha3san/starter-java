package edu.softwarelab.starter.domain.compensation;

import org.junit.jupiter.api.Test;

import static edu.softwarelab.starter.domain.compensation.CompensationDecisionPolicy.Action.NO_LEDGER_COMPENSATION;
import static edu.softwarelab.starter.domain.compensation.CompensationDecisionPolicy.Action.RELEASE_HOLD;
import static edu.softwarelab.starter.domain.compensation.CompensationDecisionPolicy.Action.RETRY_INQUIRY;
import static edu.softwarelab.starter.domain.compensation.CompensationDecisionPolicy.Action.REVERSAL_REQUIRED;
import static edu.softwarelab.starter.domain.compensation.CompensationDecisionPolicy.LedgerState.CAPTURED;
import static edu.softwarelab.starter.domain.compensation.CompensationDecisionPolicy.LedgerState.HELD;
import static edu.softwarelab.starter.domain.compensation.CompensationDecisionPolicy.LedgerState.INTERNAL_TRANSFERRED;
import static edu.softwarelab.starter.domain.compensation.CompensationDecisionPolicy.LedgerState.NOT_STARTED;
import static edu.softwarelab.starter.domain.compensation.CompensationDecisionPolicy.LedgerState.RELEASED;
import static edu.softwarelab.starter.domain.compensation.CompensationDecisionPolicy.LedgerState.REVERSED;
import static edu.softwarelab.starter.domain.compensation.CompensationDecisionPolicy.LedgerState.UNKNOWN;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class CompensationDecisionPolicyTest {

    @Test
    void doesNotCompensateWhenS2AuthoritativelyReportsNoLedgerOperation() {
        assertEquals(NO_LEDGER_COMPENSATION,
                CompensationDecisionPolicy.decide(NOT_STARTED));
    }

    @Test
    void releasesOnlyAnActiveUnconsumedHold() {
        assertEquals(RELEASE_HOLD, CompensationDecisionPolicy.decide(HELD));
    }

    @Test
    void requiresReversalForAnAlreadyPostedFinancialOperationInsteadOfReleasingTheHold() {
        assertEquals(REVERSAL_REQUIRED,
                CompensationDecisionPolicy.decide(INTERNAL_TRANSFERRED));
        assertEquals(REVERSAL_REQUIRED,
                CompensationDecisionPolicy.decide(CAPTURED));
    }

    @Test
    void doesNotRepeatAnAlreadyAppliedCompensation() {
        assertEquals(NO_LEDGER_COMPENSATION,
                CompensationDecisionPolicy.decide(RELEASED));
        assertEquals(NO_LEDGER_COMPENSATION,
                CompensationDecisionPolicy.decide(REVERSED));
    }

    @Test
    void unknownLedgerStateRequiresAnotherInquiryAndNeverAReleaseOrReversal() {
        assertEquals(RETRY_INQUIRY, CompensationDecisionPolicy.decide(UNKNOWN));
    }

    @Test
    void rejectsMissingLedgerStateInsteadOfGuessing() {
        assertThrows(IllegalArgumentException.class,
                () -> CompensationDecisionPolicy.decide(null));
    }
}
