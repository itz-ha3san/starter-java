package edu.softwarelab.starter.service;

import java.util.List;
import java.util.Objects;
import java.util.function.Function;

/**
 * Utilities for keyset pagination of the transfer-history result set.
 *
 * <p>The repository must fetch rows in descending {@code (created_at, id)}
 * order, apply owner/time/status/cursor predicates in SQL, and request
 * {@code limit + 1} rows. This class only slices that already-filtered,
 * already-ordered result; it must never be used to filter rows in memory.
 */
public final class TransferHistoryPagination {

    public static final int DEFAULT_LIMIT = 50;
    public static final int MAX_LIMIT = 200;

    private TransferHistoryPagination() {
    }

    /**
     * Resolves the history page size.
     *
     * <p>Unlike the legacy per-transfer events endpoint, the customer history
     * endpoint rejects invalid limits rather than silently clamping them.
     */
    public static int resolveLimit(Integer requestedLimit) {
        int limit = requestedLimit == null ? DEFAULT_LIMIT : requestedLimit;
        if (limit < 1 || limit > MAX_LIMIT) {
            throw new IllegalArgumentException("limit must be between 1 and " + MAX_LIMIT);
        }
        return limit;
    }

    /**
     * Builds a page from at most {@code limit + 1} rows fetched by the
     * repository. The next cursor is generated from the last row included in
     * this page, not from the extra look-ahead row.
     */
    public static <T> TransferHistoryPage<T> fromFetchedRows(
            List<T> fetchedRows,
            int limit,
            Function<T, String> cursorFactory
    ) {
        Objects.requireNonNull(fetchedRows, "fetchedRows is required");
        Objects.requireNonNull(cursorFactory, "cursorFactory is required");

        if (limit < 1 || limit > MAX_LIMIT) {
            throw new IllegalArgumentException("limit must be between 1 and " + MAX_LIMIT);
        }

        int returnedCount = Math.min(limit, fetchedRows.size());
        List<T> pageData = List.copyOf(fetchedRows.subList(0, returnedCount));

        if (fetchedRows.size() <= limit) {
            return new TransferHistoryPage<>(pageData, null);
        }

        if (pageData.isEmpty()) {
            throw new IllegalStateException("A look-ahead row exists without a page row");
        }

        String nextCursor = cursorFactory.apply(pageData.get(pageData.size() - 1));
        if (nextCursor == null || nextCursor.isBlank()) {
            throw new IllegalStateException("Cursor factory returned a blank cursor for a non-final page");
        }

        return new TransferHistoryPage<>(pageData, nextCursor);
    }
}
