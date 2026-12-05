package edu.softwarelab.starter.service;

import java.time.DateTimeException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import edu.softwarelab.starter.domain.TransferStatus;

/**
 * Validated filters for the customer transfer-history query.
 *
 * <p>Time bounds are instants: {@code fromInclusive} is inclusive and
 * {@code toExclusive} is exclusive. Inputs are required to carry an explicit
 * UTC offset and are normalized to UTC before they reach the repository.
 *
 * <p>The repository must apply these predicates in SQL before ordering and
 * limiting the result page. Filtering an already-paginated page in memory can
 * produce missing records and incorrect cursors.
 *
 * <p>This value object deliberately does not expose a history endpoint. The
 * endpoint must be wired together with the owner-scoped query so that a list
 * of transfers can never be exposed without KAN-47 access control.
 */
public record TransferHistoryFilter(
        OffsetDateTime fromInclusive,
        OffsetDateTime toExclusive,
        Set<TransferStatus> statuses
) {

    public TransferHistoryFilter {
        fromInclusive = normalizeUtc(fromInclusive);
        toExclusive = normalizeUtc(toExclusive);

        if (fromInclusive != null && toExclusive != null
                && !fromInclusive.isBefore(toExclusive)) {
            throw new IllegalArgumentException(
                    "'from' must be earlier than 'to'; the range is [from, to)");
        }

        if (statuses == null || statuses.isEmpty()) {
            statuses = Set.of();
        } else {
            EnumSet<TransferStatus> normalizedStatuses =
                    EnumSet.noneOf(TransferStatus.class);
            for (TransferStatus status : statuses) {
                if (status == null) {
                    throw new IllegalArgumentException("status must not contain a blank value");
                }
                normalizedStatuses.add(status);
            }
            statuses = Collections.unmodifiableSet(normalizedStatuses);
        }
    }

    /**
     * Parses the query parameters expected by the transfer-history API.
     *
     * @param fromValue optional ISO-8601 timestamp with an explicit UTC offset
     * @param toValue optional ISO-8601 timestamp with an explicit UTC offset
     * @param statusValues optional repeated status values; names are matched
     *                     case-insensitively against {@link TransferStatus}
     */
    public static TransferHistoryFilter fromQueryParameters(
            String fromValue,
            String toValue,
            List<String> statusValues
    ) {
        return new TransferHistoryFilter(
                parseTimestamp(fromValue, "from"),
                parseTimestamp(toValue, "to"),
                parseStatuses(statusValues)
        );
    }

    private static OffsetDateTime parseTimestamp(String value, String parameterName) {
        if (value == null) {
            return null;
        }
        if (value.isBlank()) {
            throw new IllegalArgumentException(
                    "'" + parameterName + "' must not be blank");
        }

        try {
            return OffsetDateTime.parse(value, DateTimeFormatter.ISO_OFFSET_DATE_TIME)
                    .withOffsetSameInstant(ZoneOffset.UTC);
        } catch (DateTimeException ex) {
            throw new IllegalArgumentException(
                    "'" + parameterName + "' must be an ISO-8601 date-time with an explicit UTC offset",
                    ex
            );
        }
    }

    private static Set<TransferStatus> parseStatuses(List<String> values) {
        if (values == null || values.isEmpty()) {
            return Set.of();
        }

        EnumSet<TransferStatus> parsed = EnumSet.noneOf(TransferStatus.class);
        for (String value : values) {
            if (value == null || value.isBlank()) {
                throw new IllegalArgumentException("status must not contain a blank value");
            }

            try {
                parsed.add(TransferStatus.valueOf(value.trim().toUpperCase(Locale.ROOT)));
            } catch (IllegalArgumentException ex) {
                throw new IllegalArgumentException(
                        "Unsupported transfer status: " + value,
                        ex
                );
            }
        }
        return parsed;
    }

    private static OffsetDateTime normalizeUtc(OffsetDateTime value) {
        return value == null ? null : value.withOffsetSameInstant(ZoneOffset.UTC);
    }
}
