package edu.softwarelab.starter.domain;

import java.util.EnumSet;
import java.util.Set;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pure unit test for the {@link TransferStatus} and {@link TransferEventType}
 * enums. No Spring context is loaded — these are simple value-of / count
 * checks against the lifecycle vocabularies defined in the S3 Payment service.
 */
class TransferStatusTest {

    /**
     * The S3 saga defines exactly 14 lifecycle states, including the confirmed reserved-funds and clearing stages. Adding or removing a
     * state is a contract change — fail loudly here if the count drifts.
     */
    @Test
    void transferStatusHasExactlyFourteenValues() {
        TransferStatus[] values = TransferStatus.values();
        assertEquals(14, values.length,
                "TransferStatus must define exactly 14 lifecycle states");
    }

    /**
     * Lock in the named constants we rely on throughout the saga
     * (controller DTO mapping, repository status writes, consumer
     * state-machine transitions).
     */
    @Test
    void transferStatusContainsExpectedStates() {
        Set<TransferStatus> expected = EnumSet.of(
                TransferStatus.PENDING,
                TransferStatus.RISK_CHECKING,
                TransferStatus.RISK_APPROVED,
                TransferStatus.RISK_REJECTED,
                TransferStatus.RISK_MANUAL_REVIEW,
                TransferStatus.HOLDING,
                TransferStatus.HOLD_FAILED,
                TransferStatus.FUNDS_RESERVED,
                TransferStatus.CLEARING,
                TransferStatus.EXECUTING,
                TransferStatus.COMPENSATING,
                TransferStatus.SETTLED,
                TransferStatus.FAILED,
                TransferStatus.REVERSED
        );
        assertEquals(expected, EnumSet.allOf(TransferStatus.class),
                "TransferStatus enum set must match the contract exactly");
    }

    @Test
    void transferStatusIncludesHeadlineStates() {
        // Explicitly call out the states mentioned in the spec.
        assertNotNull(TransferStatus.PENDING);
        assertNotNull(TransferStatus.SETTLED);
        assertNotNull(TransferStatus.FAILED);
        assertNotNull(TransferStatus.RISK_REJECTED);
        assertTrue(EnumSet.allOf(TransferStatus.class).contains(TransferStatus.PENDING));
        assertTrue(EnumSet.allOf(TransferStatus.class).contains(TransferStatus.SETTLED));
        assertTrue(EnumSet.allOf(TransferStatus.class).contains(TransferStatus.FAILED));
        assertTrue(EnumSet.allOf(TransferStatus.class).contains(TransferStatus.RISK_REJECTED));
    }

    @Test
    void valueOfPendingWorks() {
        TransferStatus resolved = TransferStatus.valueOf("PENDING");
        assertNotNull(resolved);
        assertSame(TransferStatus.PENDING, resolved,
                "valueOf(\"PENDING\") must return the canonical PENDING constant");
    }

    @Test
    void valueOfAllKnownNamesRoundTrips() {
        // Every enum constant must be resolvable by its name() — guards
        // against accidental rename without a matching DB migration.
        for (TransferStatus s : TransferStatus.values()) {
            assertSame(s, TransferStatus.valueOf(s.name()),
                    "Round-trip valueOf(name()) failed for " + s);
        }
    }

    /**
     * The transfer_events append-only log discriminates on 25 event types, including
     * explicit hold, capture, release, uncertainty, webhook and S1 revalidation audit points. Drift here would break the event-sourcing replay contract.
     */
    @Test
    void transferEventTypeHasExactlyTwentyFiveValues() {
        TransferEventType[] values = TransferEventType.values();
        assertEquals(25, values.length,
                "TransferEventType must define exactly 25 event types");
    }

    @Test
    void transferEventTypeContainsExpectedTypes() {
        Set<TransferEventType> expected = EnumSet.of(
                TransferEventType.CREATED,
                TransferEventType.RISK_ASSESSMENT_REQUESTED,
                TransferEventType.AUTHORIZATION_CHECKED,
                TransferEventType.RISK_ASSESSED,
                TransferEventType.RISK_ASSESSMENT_TIMEOUT,
                TransferEventType.RISK_REVIEW_EXPIRED,
                TransferEventType.RISK_REVIEW_DECISION_RECEIVED,
                TransferEventType.RISK_REVIEW_DECISION_LATE,
                TransferEventType.RISK_REVIEW_DECISION_CONFLICT,
                TransferEventType.S1_TRANSFER_REVALIDATION_REJECTED,
                TransferEventType.COMPENSATION_STUCK,
                TransferEventType.FUNDS_HOLD_REQUESTED,
                TransferEventType.FUNDS_HELD,
                TransferEventType.FUNDS_CAPTURE_REQUESTED,
                TransferEventType.FUNDS_CAPTURED,
                TransferEventType.FUNDS_RELEASE_REQUESTED,
                TransferEventType.FUNDS_RELEASED,
                TransferEventType.S2_RESULT_UNKNOWN,
                TransferEventType.S5_RESULT_RECEIVED,
                TransferEventType.S5_RESULT_IGNORED,
                TransferEventType.TRANSFER_EXECUTION_REQUESTED,
                TransferEventType.TRANSFER_EXECUTED,
                TransferEventType.TRANSFER_SETTLED,
                TransferEventType.TRANSFER_FAILED,
                TransferEventType.TRANSFER_REVERSED
        );
        assertEquals(expected, EnumSet.allOf(TransferEventType.class),
                "TransferEventType enum set must match the contract exactly");
    }

    @Test
    void transferEventTypeValueOfRiskAssessedWorks() {
        assertSame(TransferEventType.RISK_ASSESSED,
                TransferEventType.valueOf("RISK_ASSESSED"));
    }
}
