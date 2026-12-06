package edu.softwarelab.starter.messaging.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

/** Typed S2 v3 command data payloads; account identifiers are decimal account numbers. */
public final class S2CommandData {
    private S2CommandData() { }

    public record HoldFunds(
            @JsonProperty("src_account_id") String sourceAccountNumber,
            @JsonProperty("amount") long amount,
            @JsonProperty("currency") String currency) { }

    public record ExecuteInternalTransfer(
            @JsonProperty("src_account_id") String sourceAccountNumber,
            @JsonProperty("dest_account_id") String destinationAccountNumber,
            @JsonProperty("amount") long amount,
            @JsonProperty("currency") String currency) { }

    /** Contractually empty data object; transaction_id is carried by the envelope. */
    public record Empty() { }
}
