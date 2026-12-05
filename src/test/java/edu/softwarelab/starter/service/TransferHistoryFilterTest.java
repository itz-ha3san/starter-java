package edu.softwarelab.starter.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import edu.softwarelab.starter.domain.TransferStatus;

class TransferHistoryFilterTest {

    @Test
    void parsesOffsetDateTimesAndNormalizesBothBoundsToUtc() {
        TransferHistoryFilter filter = TransferHistoryFilter.fromQueryParameters(
                "2026-12-05T10:00:00+03:30",
                "2026-12-05T14:00:00+03:30",
                null
        );

        assertEquals(OffsetDateTime.parse("2026-12-05T06:30:00Z"), filter.fromInclusive());
        assertEquals(OffsetDateTime.parse("2026-12-05T10:30:00Z"), filter.toExclusive());
        assertTrue(filter.statuses().isEmpty());
    }

    @Test
    void allowsEitherTimeBoundToBeOmitted() {
        TransferHistoryFilter fromOnly = TransferHistoryFilter.fromQueryParameters(
                "2026-12-05T10:00:00+03:30", null, null);
        TransferHistoryFilter toOnly = TransferHistoryFilter.fromQueryParameters(
                null, "2026-12-05T14:00:00+03:30", null);

        assertEquals(OffsetDateTime.parse("2026-12-05T06:30:00Z"), fromOnly.fromInclusive());
        assertEquals(null, fromOnly.toExclusive());
        assertEquals(null, toOnly.fromInclusive());
        assertEquals(OffsetDateTime.parse("2026-12-05T10:30:00Z"), toOnly.toExclusive());
    }

    @Test
    void rejectsTimeRangeWithEqualOrReversedBounds() {
        assertThrows(IllegalArgumentException.class,
                () -> TransferHistoryFilter.fromQueryParameters(
                        "2026-12-05T10:00:00Z", "2026-12-05T10:00:00Z", null));

        assertThrows(IllegalArgumentException.class,
                () -> TransferHistoryFilter.fromQueryParameters(
                        "2026-12-05T11:00:00Z", "2026-12-05T10:00:00Z", null));
    }

    @Test
    void requiresAnExplicitOffsetForTimeBounds() {
        assertThrows(IllegalArgumentException.class,
                () -> TransferHistoryFilter.fromQueryParameters(
                        "2026-12-05T10:00:00", null, null));
    }

    @Test
    void rejectsBlankTimeBounds() {
        assertThrows(IllegalArgumentException.class,
                () -> TransferHistoryFilter.fromQueryParameters(" ", null, null));
    }

    @Test
    void parsesRepeatedStatusesCaseInsensitivelyAndRemovesDuplicates() {
        TransferHistoryFilter filter = TransferHistoryFilter.fromQueryParameters(
                null,
                null,
                List.of(" settled ", "FAILED", "SETTLED")
        );

        assertEquals(Set.of(TransferStatus.SETTLED, TransferStatus.FAILED), filter.statuses());
    }

    @Test
    void treatsOmittedStatusesAsNoStatusFilter() {
        assertTrue(TransferHistoryFilter.fromQueryParameters(null, null, null)
                .statuses().isEmpty());
        assertTrue(TransferHistoryFilter.fromQueryParameters(null, null, List.of())
                .statuses().isEmpty());
    }

    @Test
    void rejectsUnknownAndBlankStatuses() {
        assertThrows(IllegalArgumentException.class,
                () -> TransferHistoryFilter.fromQueryParameters(null, null, List.of("NOT_A_STATUS")));
        assertThrows(IllegalArgumentException.class,
                () -> TransferHistoryFilter.fromQueryParameters(null, null, List.of(" ")));
    }

    @Test
    void normalizesDirectlyConstructedTimeBoundsToUtc() {
        TransferHistoryFilter filter = new TransferHistoryFilter(
                OffsetDateTime.parse("2026-12-05T10:00:00+03:30"),
                null,
                Set.of(TransferStatus.PENDING)
        );

        assertEquals(OffsetDateTime.parse("2026-12-05T06:30:00Z"), filter.fromInclusive());
        assertEquals(Set.of(TransferStatus.PENDING), filter.statuses());
    }
}
