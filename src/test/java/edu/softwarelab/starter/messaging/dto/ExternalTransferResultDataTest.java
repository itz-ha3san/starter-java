package edu.softwarelab.starter.messaging.dto;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

class ExternalTransferResultDataTest {
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();

    private static java.util.Map<String, Object> validSnapshot() {
        return java.util.Map.of(
                "dest_iban", "IR430120000000000000000001",
                "amount", 2_500_000L,
                "currency", "IRR",
                "external_reference", "S5-REF-001",
                "status", "SETTLED",
                "updated_at", "2026-12-22T12:00:00Z");
    }

    @Test
    void acceptsTheExactClosedSnapshotSchema() {
        ExternalTransferResultData result =
                ExternalTransferResultData.fromContract(validSnapshot(), mapper);

        assertEquals("IR430120000000000000000001", result.destIban());
        assertEquals(2_500_000L, result.amount());
        assertEquals("SETTLED", result.status());
    }

    @Test
    void rejectsUnknownMissingAndWronglyTypedSnapshotFields() {
        var withUnknownField = new java.util.HashMap<>(validSnapshot());
        withUnknownField.put("unexpected", "must-not-be-ignored");
        assertThrows(IllegalArgumentException.class,
                () -> ExternalTransferResultData.fromContract(withUnknownField, mapper));

        var missingField = new java.util.HashMap<>(validSnapshot());
        missingField.remove("external_reference");
        assertThrows(IllegalArgumentException.class,
                () -> ExternalTransferResultData.fromContract(missingField, mapper));

        var stringAmount = new java.util.HashMap<>(validSnapshot());
        stringAmount.put("amount", "2500000");
        assertThrows(IllegalArgumentException.class,
                () -> ExternalTransferResultData.fromContract(stringAmount, mapper));

        var floatingAmount = new java.util.HashMap<>(validSnapshot());
        floatingAmount.put("amount", 2_500_000.0d);
        assertThrows(IllegalArgumentException.class,
                () -> ExternalTransferResultData.fromContract(floatingAmount, mapper));

        var nonUtcTimestamp = new java.util.HashMap<>(validSnapshot());
        nonUtcTimestamp.put("updated_at", "2026-12-22T12:00:00+00:00");
        assertThrows(IllegalArgumentException.class,
                () -> ExternalTransferResultData.fromContract(nonUtcTimestamp, mapper));
    }
}
