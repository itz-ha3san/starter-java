package edu.softwarelab.starter.domain;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * Immutable receipt for an S4 manual-review delivery. The delivery and decision
 * identifiers make at-least-once HTTP delivery idempotent.
 */
public record ReviewDecisionRecord(
        UUID deliveryId,
        UUID decisionId,
        UUID transactionId,
        String decision,
        OffsetDateTime evaluatedAt,
        String reasonsJson,
        String payloadHash,
        String applicationStatus,
        OffsetDateTime receivedAt
) { }
