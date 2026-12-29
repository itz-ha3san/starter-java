package edu.softwarelab.starter.domain;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * Domain representation of a row in the {@code transfers} table.
 *
 * <p>Canonical customer transfer identity uses {@code sourceSheba} and
 * {@code destinationSheba} (internal) or {@code destIban} (external).
 * {@code sourceAccountNumber} and {@code destAccountNumber} remain nullable
 * only for historical rows and legacy Kafka unit tests.
 */
public record Transfer(
        UUID id,
        String sourceAccountNumber,
        String destAccountNumber,
        String destIban,
        UUID sourceAccountId,
        UUID destAccountId,
        long amount,
        String currency,
        TransferStatus status,
        boolean isInternal,
        String description,
        String idempotencyKey,
        UUID correlationId,
        String requestHash,
        String riskDecision,
        Integer riskScore,
        String externalReference,
        OffsetDateTime createdAt,
        OffsetDateTime updatedAt,
        long version,
        UUID ownerId,
        UUID riskDecisionId,
        String reviewReason,
        OffsetDateTime reviewDeadlineAt,
        String failureReason,
        String sourceSheba,
        String destinationSheba
) {
    /** Backward-compatible constructor for existing tests and modules without Sheba fields. */
    public Transfer(
            UUID id, String sourceAccountNumber, String destAccountNumber, String destIban,
            UUID sourceAccountId, UUID destAccountId, long amount, String currency,
            TransferStatus status, boolean isInternal, String description, String idempotencyKey,
            UUID correlationId, String requestHash, String riskDecision, Integer riskScore,
            String externalReference, OffsetDateTime createdAt, OffsetDateTime updatedAt,
            long version, UUID ownerId, UUID riskDecisionId, String reviewReason,
            OffsetDateTime reviewDeadlineAt, String failureReason) {
        this(id, sourceAccountNumber, destAccountNumber, destIban, sourceAccountId, destAccountId,
                amount, currency, status, isInternal, description, idempotencyKey, correlationId,
                requestHash, riskDecision, riskScore, externalReference, createdAt, updatedAt,
                version, ownerId, riskDecisionId, reviewReason, reviewDeadlineAt, failureReason,
                null, null);
    }

    /** Backward-compatible constructor retained for existing tests and seed fixtures. */
    public Transfer(
            UUID id, String sourceAccountNumber, String destAccountNumber, String destIban,
            UUID sourceAccountId, UUID destAccountId, long amount, String currency,
            TransferStatus status, boolean isInternal, String description, String idempotencyKey,
            UUID correlationId, String requestHash, String riskDecision, Integer riskScore,
            String externalReference, OffsetDateTime createdAt, OffsetDateTime updatedAt,
            long version) {
        this(id, sourceAccountNumber, destAccountNumber, destIban, sourceAccountId, destAccountId,
                amount, currency, status, isInternal, description, idempotencyKey, correlationId,
                requestHash, riskDecision, riskScore, externalReference, createdAt, updatedAt,
                version, null, null, null, null, null, null, null);
    }
}
