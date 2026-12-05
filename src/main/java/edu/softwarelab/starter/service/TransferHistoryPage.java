package edu.softwarelab.starter.service;

import java.util.List;

/**
 * One page of transfer-history results.
 *
 * @param data records in descending {@code (created_at, id)} order
 * @param cursorNext opaque cursor for the next page, or {@code null} at end
 */
public record TransferHistoryPage<T>(List<T> data, String cursorNext) {

    public TransferHistoryPage {
        data = List.copyOf(data);
    }
}
