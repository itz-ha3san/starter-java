package edu.softwarelab.starter.api;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import com.fasterxml.jackson.databind.JsonNode;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/** Exact S3 consumer-side payload for S4 US-07 final human-review delivery. */
public record S4ManualRiskDecisionRequest(
        @JsonProperty("decision_id") @NotNull UUID decisionId,
        @JsonProperty("transaction_id") @NotNull UUID transactionId,
        @JsonProperty("decision") @NotBlank @Pattern(regexp = "APPROVE|REJECT") String decision,
        @JsonProperty("evaluated_at") @NotNull OffsetDateTime evaluatedAt,
        @JsonProperty("reasons") @NotEmpty List<@Valid DecisionReason> reasons) {

    public record DecisionReason(
            @JsonProperty("code") @NotBlank @Size(max = 100) String code,
            @JsonProperty("message") @NotBlank @Size(max = 1000) String message,
            @JsonProperty("rule_id") UUID ruleId,
            @JsonProperty("rule_revision") Integer ruleRevision,
            @JsonProperty("rule_snapshot") JsonNode ruleSnapshot) {
        public DecisionReason(String code, String message, UUID ruleId, Integer ruleRevision) {
            this(code, message, ruleId, ruleRevision, null);
        }
    }
}
