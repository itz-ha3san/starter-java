package edu.softwarelab.starter.service;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

import edu.softwarelab.starter.domain.TransferStatus;

/**
 * Opaque keyset cursor for transfer history.
 *
 * <p>The cursor identifies the last row returned by a page using the stable
 * ordering tuple {@code (created_at, id)}. It is bound to the authenticated
 * owner and normalized history filters through a SHA-256 query fingerprint.
 * It is not an authorization token: every repository query must still apply
 * the owner predicate independently.
 *
 * <p>Wire representation: Base64 URL-safe (without padding) of four
 * newline-separated fields: version, UTC creation instant, transfer UUID,
 * and query fingerprint. The representation is versioned so it can evolve
 * without silently interpreting old cursors under new semantics.
 */
public record TransferHistoryCursor(
        OffsetDateTime createdAt,
        UUID transferId,
        String queryFingerprint
) {

    private static final String VERSION = "v1";
    private static final int MAX_ENCODED_LENGTH = 512;
    private static final Pattern FINGERPRINT_PATTERN = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern BASE64_URL_PATTERN = Pattern.compile("[A-Za-z0-9_-]+");

    public TransferHistoryCursor {
        Objects.requireNonNull(createdAt, "createdAt is required");
        Objects.requireNonNull(transferId, "transferId is required");
        createdAt = createdAt.withOffsetSameInstant(ZoneOffset.UTC);

        if (queryFingerprint == null
                || !FINGERPRINT_PATTERN.matcher(queryFingerprint).matches()) {
            throw new IllegalArgumentException("queryFingerprint must be a lowercase SHA-256 hex value");
        }
    }

    /**
     * Encodes this cursor into an opaque URL-safe query-parameter value.
     */
    public String encode() {
        String payload = String.join("\n",
                VERSION,
                DateTimeFormatter.ISO_INSTANT.format(createdAt.toInstant()),
                transferId.toString(),
                queryFingerprint
        );
        return Base64.getUrlEncoder().withoutPadding()
                .encodeToString(payload.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Parses a cursor and verifies that it belongs to the current owner/filter
     * query. The expected fingerprint must be computed server-side.
     *
     * @throws IllegalArgumentException if the cursor is malformed, unsupported,
     *                                  or belongs to a different query scope
     */
    public static TransferHistoryCursor decode(String encoded, String expectedFingerprint) {
        validateFingerprint(expectedFingerprint);

        if (encoded == null || encoded.isBlank()) {
            throw new IllegalArgumentException("cursor must not be blank");
        }
        if (encoded.length() > MAX_ENCODED_LENGTH
                || !BASE64_URL_PATTERN.matcher(encoded).matches()) {
            throw new IllegalArgumentException("Invalid transfer history cursor encoding");
        }

        final String payload;
        try {
            byte[] decoded = Base64.getUrlDecoder().decode(encoded);
            payload = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(decoded))
                    .toString();
        } catch (IllegalArgumentException | CharacterCodingException ex) {
            throw new IllegalArgumentException("Invalid transfer history cursor encoding", ex);
        }

        String[] parts = payload.split("\n", -1);
        if (parts.length != 4 || !VERSION.equals(parts[0])) {
            throw new IllegalArgumentException("Unsupported or malformed transfer history cursor");
        }

        final Instant instant;
        final UUID id;
        try {
            instant = Instant.parse(parts[1]);
            if (!DateTimeFormatter.ISO_INSTANT.format(instant).equals(parts[1])) {
                throw new IllegalArgumentException("Cursor timestamp must use canonical UTC format");
            }
            id = UUID.fromString(parts[2]);
            if (!id.toString().equals(parts[2])) {
                throw new IllegalArgumentException("Transfer UUID is not canonical");
            }
        } catch (RuntimeException ex) {
            throw new IllegalArgumentException("Invalid transfer history cursor position", ex);
        }

        validateFingerprint(parts[3]);
        boolean sameScope = MessageDigest.isEqual(
                expectedFingerprint.getBytes(StandardCharsets.US_ASCII),
                parts[3].getBytes(StandardCharsets.US_ASCII)
        );
        if (!sameScope) {
            throw new IllegalArgumentException("Cursor does not belong to this owner and filter query");
        }

        return new TransferHistoryCursor(
                OffsetDateTime.ofInstant(instant, ZoneOffset.UTC),
                id,
                parts[3]
        );
    }

    /**
     * Computes a stable fingerprint over the authenticated owner and normalized
     * time/status filters. The page size is intentionally excluded so a client
     * can change limit while continuing the same result set.
     */
    public static String fingerprint(String ownerId, TransferHistoryFilter filter) {
        if (ownerId == null || ownerId.isBlank()) {
            throw new IllegalArgumentException("Authenticated owner id is required for cursor scope");
        }
        Objects.requireNonNull(filter, "history filter is required");

        List<String> statuses = filter.statuses().stream()
                .map(TransferStatus::name)
                .sorted()
                .toList();

        StringBuilder canonical = new StringBuilder();
        appendCanonicalField(canonical, ownerId);
        appendCanonicalField(canonical, formatBound(filter.fromInclusive()));
        appendCanonicalField(canonical, formatBound(filter.toExclusive()));
        appendCanonicalField(canonical, String.join(",", statuses));

        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(canonical.toString().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is not available", impossible);
        }
    }

    private static String formatBound(OffsetDateTime value) {
        return value == null ? null : DateTimeFormatter.ISO_INSTANT.format(value.toInstant());
    }

    private static void appendCanonicalField(StringBuilder target, String value) {
        if (value == null) {
            target.append("-1:");
        } else {
            int utf8Length = value.getBytes(StandardCharsets.UTF_8).length;
            target.append(utf8Length).append(':').append(value);
        }
    }

    private static void validateFingerprint(String fingerprint) {
        if (fingerprint == null
                || !FINGERPRINT_PATTERN.matcher(fingerprint).matches()) {
            throw new IllegalArgumentException("Expected query fingerprint must be a lowercase SHA-256 hex value");
        }
    }
}
