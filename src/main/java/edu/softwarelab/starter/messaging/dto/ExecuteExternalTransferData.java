package edu.softwarelab.starter.messaging.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * {@code data} payload of the {@code ExecuteExternalTransfer.v3} command
 * (S3 → S5).
 *
 * <p>JSON shape per {@code asyncapi/asyncS5.yaml}: snake_case keys
 * ({@code dest_iban}, {@code amount}, {@code currency}, {@code settlement_type}).
 *
 * @param destIban       Iranian IBAN of the destination (GEN-13)
 * @param amount         positive integer Iranian rials
 * @param currency       ISO 4217 currency code (always {@code IRR})
 * @param settlementType S5 settlement rail ({@code RTGS}, {@code SATNA}, {@code PAYA}, {@code ACH});
 *                       defaults to {@code RTGS}
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ExecuteExternalTransferData(
        @JsonProperty("dest_iban") String destIban,
        @JsonProperty("amount") long amount,
        @JsonProperty("currency") String currency,
        @JsonProperty("settlement_type") String settlementType
) {
    public static final String DEFAULT_SETTLEMENT_TYPE = "RTGS";

    public ExecuteExternalTransferData {
        if (settlementType == null || settlementType.isBlank()) {
            settlementType = DEFAULT_SETTLEMENT_TYPE;
        }
    }

    /** Backward-compatible constructor defaulting {@code settlement_type} to {@code RTGS}. */
    public ExecuteExternalTransferData(String destIban, long amount, String currency) {
        this(destIban, amount, currency, DEFAULT_SETTLEMENT_TYPE);
    }
}
