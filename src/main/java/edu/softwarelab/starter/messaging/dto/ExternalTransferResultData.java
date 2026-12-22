package edu.softwarelab.starter.messaging.dto;

import java.time.OffsetDateTime;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.Set;

/**
 * {@code data} payload of the {@code ExecuteExternalTransferResult.v3} reply
 * (S5 → S3).
 *
 * <p>For this execution-result message, {@code status} is one of
 * {@code ACCEPTED|PROCESSING|SETTLED}. The broader
 * {@code ExternalTransferSnapshot} used by Inquiry also supports
 * {@code FAILED|UNKNOWN}; those statuses are intentionally not valid here.
 *
 * @param destIban          Iranian IBAN of the destination
 * @param amount            positive integer Iranian rials
 * @param currency          ISO 4217 currency code (always {@code IRR})
 * @param externalReference S5 settlement reference
 * @param status            execution-result status
 * @param updatedAt         UTC time at which S5 last updated the transfer state
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ExternalTransferResultData(
        @JsonProperty("dest_iban") String destIban,
        @JsonProperty("amount") long amount,
        @JsonProperty("currency") String currency,
        @JsonProperty("external_reference") String externalReference,
        @JsonProperty("status") String status,
        @JsonProperty("updated_at") OffsetDateTime updatedAt
) {
    private static final Set<String> REQUIRED_FIELDS = Set.of(
            "dest_iban", "amount", "currency", "external_reference", "status", "updated_at");

    /**
     * Parse the closed ExternalTransferSnapshot contract. Jackson's normal
     * convertValue path can ignore unknown properties and coerce strings into
     * numbers; financial state updates must reject both behaviours.
     */
    public static ExternalTransferResultData fromContract(Object value, ObjectMapper mapper) {
        if (value == null || mapper == null) {
            throw new IllegalArgumentException("S5 snapshot data and mapper are required");
        }
        final JsonNode node;
        try {
            node = mapper.valueToTree(value);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("S5 snapshot data is not valid JSON", ex);
        }
        if (node == null || !node.isObject() || node.size() != REQUIRED_FIELDS.size()) {
            throw new IllegalArgumentException("S5 snapshot must be an object with exactly the six contract fields");
        }
        java.util.Set<String> actualFields = new java.util.HashSet<>();
        node.fieldNames().forEachRemaining(actualFields::add);
        if (!REQUIRED_FIELDS.equals(actualFields)
                || !node.path("dest_iban").isTextual()
                || !node.path("amount").isIntegralNumber()
                || !node.path("amount").canConvertToLong()
                || !node.path("currency").isTextual()
                || !node.path("external_reference").isTextual()
                || !node.path("status").isTextual()
                || !node.path("updated_at").isTextual()
                || !node.path("updated_at").asText().endsWith("Z")) {
            throw new IllegalArgumentException("S5 snapshot fields do not match the closed contract schema");
        }
        try {
            return mapper.treeToValue(node, ExternalTransferResultData.class);
        } catch (JsonProcessingException ex) {
            throw new IllegalArgumentException("S5 snapshot timestamp or field value is invalid", ex);
        }
    }
}
