package edu.softwarelab.starter.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

class TransferHistoryPaginationTest {

    @Test
    void usesDefaultAndAcceptsBoundaryLimits() {
        assertEquals(50, TransferHistoryPagination.resolveLimit(null));
        assertEquals(1, TransferHistoryPagination.resolveLimit(1));
        assertEquals(200, TransferHistoryPagination.resolveLimit(200));
    }

    @Test
    void rejectsLimitsOutsideTheDocumentedRange() {
        assertThrows(IllegalArgumentException.class,
                () -> TransferHistoryPagination.resolveLimit(0));
        assertThrows(IllegalArgumentException.class,
                () -> TransferHistoryPagination.resolveLimit(-1));
        assertThrows(IllegalArgumentException.class,
                () -> TransferHistoryPagination.resolveLimit(201));
    }

    @Test
    void returnsEmptyPageWithoutCursorWhenNoRowsExist() {
        TransferHistoryPage<String> page = TransferHistoryPagination.fromFetchedRows(
                List.of(), 10, value -> value);

        assertTrue(page.data().isEmpty());
        assertNull(page.cursorNext());
    }

    @Test
    void doesNotCreateCursorForFinalPage() {
        AtomicInteger cursorCalls = new AtomicInteger();

        TransferHistoryPage<String> page = TransferHistoryPagination.fromFetchedRows(
                List.of("row-1", "row-2"), 2, value -> {
                    cursorCalls.incrementAndGet();
                    return "unused";
                });

        assertEquals(List.of("row-1", "row-2"), page.data());
        assertNull(page.cursorNext());
        assertEquals(0, cursorCalls.get());
    }

    @Test
    void usesLastReturnedRowRatherThanLookAheadRowForNextCursor() {
        TransferHistoryPage<String> page = TransferHistoryPagination.fromFetchedRows(
                List.of("row-1", "row-2", "look-ahead"), 2, value -> "cursor-for-" + value);

        assertEquals(List.of("row-1", "row-2"), page.data());
        assertEquals("cursor-for-row-2", page.cursorNext());
    }

    @Test
    void returnsAnImmutableCopyOfPageData() {
        TransferHistoryPage<String> page = TransferHistoryPagination.fromFetchedRows(
                List.of("row-1"), 1, value -> value);

        assertThrows(UnsupportedOperationException.class, () -> page.data().add("row-2"));
    }

    @Test
    void rejectsInvalidLimitAndMissingInput() {
        assertThrows(IllegalArgumentException.class,
                () -> TransferHistoryPagination.fromFetchedRows(List.of("row"), 0, value -> value));
        assertThrows(NullPointerException.class,
                () -> TransferHistoryPagination.<String>fromFetchedRows(null, 1, value -> value));
        assertThrows(NullPointerException.class,
                () -> TransferHistoryPagination.fromFetchedRows(List.of("row"), 1, null));
    }

    @Test
    void rejectsBlankCursorForANonFinalPage() {
        assertThrows(IllegalStateException.class,
                () -> TransferHistoryPagination.fromFetchedRows(
                        List.of("row-1", "row-2"), 1, value -> " "));
    }
}
