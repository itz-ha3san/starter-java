package edu.softwarelab.starter.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;

class TransferHistoryCursorTest {

    private static final UUID TRANSFER_ID =
            UUID.fromString("123e4567-e89b-12d3-a456-426614174000");

    @Test
    void roundTripsCursorAndNormalizesItsTimestampToUtc() {
        TransferHistoryFilter filter = TransferHistoryFilter.fromQueryParameters(
                "2026-12-05T10:00:00+03:30",
                "2026-12-06T10:00:00+03:30",
                List.of("SETTLED", "FAILED")
        );
        String fingerprint = TransferHistoryCursor.fingerprint("owner-1", filter);
        TransferHistoryCursor original = new TransferHistoryCursor(
                OffsetDateTime.parse("2026-12-05T10:00:00+03:30"),
                TRANSFER_ID,
                fingerprint
        );

        String encoded = original.encode();
        TransferHistoryCursor decoded = TransferHistoryCursor.decode(encoded, fingerprint);

        assertTrue(encoded.matches("[A-Za-z0-9_-]+"));
        assertEquals(OffsetDateTime.parse("2026-12-05T06:30:00Z"), decoded.createdAt());
        assertEquals(TRANSFER_ID, decoded.transferId());
        assertEquals(fingerprint, decoded.queryFingerprint());
    }

    @Test
    void fingerprintIsStableAcrossStatusOrderAndDuplicateValues() {
        TransferHistoryFilter first = TransferHistoryFilter.fromQueryParameters(
                "2026-12-05T10:00:00+03:30",
                null,
                List.of("SETTLED", "FAILED")
        );
        TransferHistoryFilter second = TransferHistoryFilter.fromQueryParameters(
                "2026-12-05T06:30:00Z",
                null,
                List.of("failed", "settled", "SETTLED")
        );

        assertEquals(
                TransferHistoryCursor.fingerprint("owner-1", first),
                TransferHistoryCursor.fingerprint("owner-1", second)
        );
    }

    @Test
    void fingerprintChangesWhenOwnerOrAnyResultFilterChanges() {
        TransferHistoryFilter base = TransferHistoryFilter.fromQueryParameters(
                "2026-12-05T00:00:00Z", null, List.of("SETTLED"));
        TransferHistoryFilter changedTime = TransferHistoryFilter.fromQueryParameters(
                "2026-12-06T00:00:00Z", null, List.of("SETTLED"));
        TransferHistoryFilter changedStatus = TransferHistoryFilter.fromQueryParameters(
                "2026-12-05T00:00:00Z", null, List.of("FAILED"));

        String original = TransferHistoryCursor.fingerprint("owner-1", base);
        assertNotEquals(original, TransferHistoryCursor.fingerprint("owner-2", base));
        assertNotEquals(original, TransferHistoryCursor.fingerprint("owner-1", changedTime));
        assertNotEquals(original, TransferHistoryCursor.fingerprint("owner-1", changedStatus));
    }

    @Test
    void rejectsCursorReusedByAnotherOwnerOrDifferentFilters() {
        TransferHistoryFilter filter = TransferHistoryFilter.fromQueryParameters(null, null, null);
        String ownerOneFingerprint = TransferHistoryCursor.fingerprint("owner-1", filter);
        String ownerTwoFingerprint = TransferHistoryCursor.fingerprint("owner-2", filter);
        String encoded = new TransferHistoryCursor(
                OffsetDateTime.parse("2026-12-05T00:00:00Z"),
                TRANSFER_ID,
                ownerOneFingerprint
        ).encode();

        assertThrows(IllegalArgumentException.class,
                () -> TransferHistoryCursor.decode(encoded, ownerTwoFingerprint));
    }

    @Test
    void rejectsBlankOversizedAndNonUrlSafeInput() {
        String fingerprint = TransferHistoryCursor.fingerprint(
                "owner-1", TransferHistoryFilter.fromQueryParameters(null, null, null));

        assertThrows(IllegalArgumentException.class,
                () -> TransferHistoryCursor.decode(" ", fingerprint));
        assertThrows(IllegalArgumentException.class,
                () -> TransferHistoryCursor.decode("A".repeat(513), fingerprint));
        assertThrows(IllegalArgumentException.class,
                () -> TransferHistoryCursor.decode("abc+def", fingerprint));
    }

    @Test
    void rejectsUnknownVersionMalformedPayloadAndInvalidPosition() {
        String fingerprint = TransferHistoryCursor.fingerprint(
                "owner-1", TransferHistoryFilter.fromQueryParameters(null, null, null));

        assertInvalidPayload("v2\n2026-12-05T00:00:00Z\n" + TRANSFER_ID + "\n" + fingerprint, fingerprint);
        assertInvalidPayload("v1\nnot-a-time\n" + TRANSFER_ID + "\n" + fingerprint, fingerprint);
        assertInvalidPayload("v1\n2026-12-05T01:00:00+01:00\n" + TRANSFER_ID + "\n" + fingerprint, fingerprint);
        assertInvalidPayload("v1\n2026-12-05T00:00:00Z\nnot-a-uuid\n" + fingerprint, fingerprint);
        assertInvalidPayload("v1\n2026-12-05T00:00:00Z\n1-1-1-1-1\n" + fingerprint, fingerprint);
        assertInvalidPayload("v1\n2026-12-05T00:00:00Z\n" + TRANSFER_ID, fingerprint);
        assertInvalidPayload("v1\n2026-12-05T00:00:00Z\n" + TRANSFER_ID
                + "\n" + "0".repeat(64), fingerprint);
    }

    @Test
    void rejectsMissingOwnerAndInvalidExpectedFingerprint() {
        TransferHistoryFilter filter = TransferHistoryFilter.fromQueryParameters(null, null, null);
        assertThrows(IllegalArgumentException.class,
                () -> TransferHistoryCursor.fingerprint(" ", filter));

        assertThrows(IllegalArgumentException.class,
                () -> TransferHistoryCursor.decode("abc", "not-a-fingerprint"));
    }

    private static void assertInvalidPayload(String payload, String expectedFingerprint) {
        String encoded = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(payload.getBytes(StandardCharsets.UTF_8));
        assertThrows(IllegalArgumentException.class,
                () -> TransferHistoryCursor.decode(encoded, expectedFingerprint));
    }
}
