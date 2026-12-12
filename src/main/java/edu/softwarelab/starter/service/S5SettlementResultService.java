package edu.softwarelab.starter.service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.UUID;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import edu.softwarelab.starter.domain.Transfer;
import edu.softwarelab.starter.domain.TransferEvent;
import edu.softwarelab.starter.domain.TransferEventType;
import edu.softwarelab.starter.domain.TransferRepository;
import edu.softwarelab.starter.domain.TransferStatus;
import edu.softwarelab.starter.messaging.MessageEnvelope;
import edu.softwarelab.starter.messaging.dto.ExternalTransferResultData;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Idempotent S5 settlement-result application shared by Kafka and the
 * Session-09 HTTP Webhook. The incoming event identity and transfer mutation
 * are committed in the same PostgreSQL transaction.
 *
 * <p>S5 acceptance is not final settlement. After S5 reports SETTLED, this
 * service queues S2 CaptureFunds; only the typed S2 CAPTURED reply sets S3 to
 * SETTLED. Rejection/failure queues S2 ReleaseFunds and remains COMPENSATING
 * until S2 confirms RELEASED.
 */
@Service
public class S5SettlementResultService {
    private static final Logger log = LoggerFactory.getLogger(S5SettlementResultService.class);
    private static final String CONSUMER = "S5";

    private final TransferRepository transfers;
    private final SagaCommandService commands;
    private final ObjectMapper objectMapper;

    public S5SettlementResultService(TransferRepository transfers,
                                     SagaCommandService commands,
                                     ObjectMapper objectMapper) {
        this.transfers = transfers;
        this.commands = commands;
        this.objectMapper = objectMapper;
    }

    @Transactional
    public Outcome receive(UUID eventId, MessageEnvelope envelope) {
        validateEnvelope(eventId, envelope);
        UUID transferId = envelope.getTransactionId();
        Transfer transfer = transfers.findByIdForUpdate(transferId)
                .orElseThrow(() -> new NoSuchElementException("Transfer not found: " + transferId));
        if (transfer.isInternal()) {
            throw new IllegalArgumentException("S5 settlement result cannot target an internal transfer");
        }
        if (!java.util.Objects.equals(transfer.correlationId(), envelope.getCorrelationId())) {
            throw new IllegalArgumentException("S5 result correlation_id does not match the transfer");
        }
        if (!commands.operationId("s5-external-transfer", transferId).equals(envelope.getOperationId())
                || !commands.messageId("s5-external-transfer", transferId).equals(envelope.getCausationId())) {
            throw new IllegalArgumentException("S5 result operation_id/causation_id does not match the persisted external-transfer step");
        }

        String outcome = envelope.getOutcome();
        boolean hasData = envelope.getData() != null;
        boolean hasError = envelope.getError() != null;
        if ("APPLIED".equals(outcome) && (!hasData || hasError)) {
            throw new IllegalArgumentException("S5 APPLIED result requires data and must not contain error");
        }
        if (("REJECTED".equals(outcome) || "UNKNOWN".equals(outcome)) && (!hasError || hasData)) {
            throw new IllegalArgumentException("S5 REJECTED/UNKNOWN result requires error and must not contain data");
        }
        if ("PENDING".equals(outcome) && (hasData || hasError)) {
            throw new IllegalArgumentException("S5 PENDING result must not contain data or error");
        }
        if (!java.util.Set.of("APPLIED", "REJECTED", "UNKNOWN", "PENDING").contains(outcome)) {
            throw new IllegalArgumentException("Unsupported S5 result outcome: " + outcome);
        }

        String payloadHash = payloadHash(envelope);
        boolean firstDelivery = transfers.registerProcessedEvent(CONSUMER, eventId, transferId, payloadHash);
        if (!firstDelivery) {
            log.info("Duplicate S5 event ignored transfer={} event_id={} correlation_id={}",
                    transferId, eventId, envelope.getCorrelationId());
            return Outcome.DUPLICATE;
        }

        if (isTerminal(transfer.status())) {
            audit(transferId, TransferEventType.S5_RESULT_IGNORED, eventId, envelope,
                    Map.of("reason", "transfer is already terminal",
                            "current_status", transfer.status().name()));
            return Outcome.IGNORED;
        }

        if ("UNKNOWN".equals(outcome) || "PENDING".equals(outcome)) {
            audit(transferId, TransferEventType.S5_RESULT_RECEIVED, eventId, envelope,
                    Map.of("result", outcome, "action", "keep_non_terminal_state"));
            return Outcome.APPLIED;
        }

        if ("REJECTED".equals(outcome)) {
            if (!awaitingS5FinalDecision(transfer.status())) {
                audit(transferId, TransferEventType.S5_RESULT_IGNORED, eventId, envelope,
                        Map.of("reason", "S5 rejection arrived outside the external-settlement decision window",
                                "current_status", transfer.status().name()));
                return Outcome.IGNORED;
            }
            audit(transferId, TransferEventType.S5_RESULT_RECEIVED, eventId, envelope,
                    Map.of("result", "REJECTED", "error", envelope.getError()));
            if (!claimFinalDecision(transfer, "FAILED", eventId, payloadHash, envelope)) {
                return Outcome.IGNORED;
            }
            beginRelease(transfer, eventId, envelope, null,
                    Map.of("reason", "S5 rejected the external settlement command",
                            "error", envelope.getError()));
            return Outcome.APPLIED;
        }

        if (!"APPLIED".equals(outcome)) {
            throw new IllegalArgumentException("Unsupported S5 result outcome: " + outcome);
        }

        ExternalTransferResultData data = convertData(envelope.getData());
        validateImmutableTransferFacts(transfer, data);

        Map<String, Object> details = new LinkedHashMap<>();
        details.put("status", data.status());
        details.put("external_reference", data.externalReference());
        details.put("updated_at", data.updatedAt());
        details.put("event_id", eventId);
        audit(transferId, TransferEventType.S5_RESULT_RECEIVED, eventId, envelope, details);

        switch (data.status() == null ? "" : data.status()) {
            case "ACCEPTED", "PROCESSING" -> markClearing(transfer, eventId, envelope, data);
            case "SETTLED" -> {
                if (!awaitingS5FinalDecision(transfer.status())) {
                    audit(transferId, TransferEventType.S5_RESULT_IGNORED, eventId, envelope,
                            Map.of("reason", "S5 settlement arrived outside the external-settlement decision window",
                                    "current_status", transfer.status().name()));
                    return Outcome.IGNORED;
                }
                if (!claimFinalDecision(transfer, "SETTLED", eventId, payloadHash, envelope)) {
                    return Outcome.IGNORED;
                }
                queueCapture(transfer, eventId, envelope, data);
            }
            case "FAILED" -> {
                if (!awaitingS5FinalDecision(transfer.status())) {
                    audit(transferId, TransferEventType.S5_RESULT_IGNORED, eventId, envelope,
                            Map.of("reason", "S5 failure arrived outside the external-settlement decision window",
                                    "current_status", transfer.status().name()));
                    return Outcome.IGNORED;
                }
                if (!claimFinalDecision(transfer, "FAILED", eventId, payloadHash, envelope)) {
                    return Outcome.IGNORED;
                }
                beginRelease(transfer, eventId, envelope, data.externalReference(),
                        Map.of("reason", "S5 reported a definitive settlement failure",
                                "external_reference", data.externalReference()));
            }
            case "UNKNOWN" -> {
                if (!awaitingS5FinalDecision(transfer.status())) {
                    audit(transferId, TransferEventType.S5_RESULT_IGNORED, eventId, envelope,
                            Map.of(
                                    "reason", "S5 UNKNOWN snapshot arrived outside the external-settlement decision window",
                                    "current_status", transfer.status().name()));
                    return Outcome.IGNORED;
                }

                if (!transfers.updateExternalReferenceAndStatus(
                        transfer.id(),
                        data.externalReference(),
                        transfer.status(),
                        transfer.version()))
                    throw new IllegalStateException("Could not persist S5 external reference for UNKNOWN snapshot");

                log.warn("S5 status UNKNOWN; reference persisted and transfer remains non-terminal transfer={} event_id={}",
                        transferId, eventId);
            }
            default -> throw new IllegalArgumentException("Unsupported S5 external transfer status: " + data.status());
        }
        return Outcome.APPLIED;
    }

    private static boolean awaitingS5FinalDecision(TransferStatus status) {
        return status == TransferStatus.FUNDS_RESERVED
                || status == TransferStatus.CLEARING
                || status == TransferStatus.EXECUTING;
    }

    private boolean claimFinalDecision(Transfer transfer, String decision, UUID eventId,
                                       String payloadHash, MessageEnvelope envelope) {
        TransferRepository.S5FinalDecisionRegistration registration =
                transfers.registerS5FinalDecision(transfer.id(), decision, eventId, payloadHash);
        if (registration == TransferRepository.S5FinalDecisionRegistration.RECORDED) {
            return true;
        }

        String reason = registration == TransferRepository.S5FinalDecisionRegistration.ALREADY_RECORDED
                ? "an S5 final decision was already recorded for this transfer"
                : "a conflicting S5 final decision was already recorded; first decision remains authoritative";
        audit(transfer.id(), TransferEventType.S5_RESULT_IGNORED, eventId, envelope,
                Map.of("reason", reason, "incoming_decision", decision));
        log.warn("S5 final decision ignored transfer={} incoming={} registration={} event_id={} correlation_id={}",
                transfer.id(), decision, registration, eventId, envelope.getCorrelationId());
        return false;
    }

    private void markClearing(Transfer transfer, UUID eventId,
                              MessageEnvelope envelope, ExternalTransferResultData data) {
        TransferStatus acceptedStatus;
        if (transfer.status() == TransferStatus.FUNDS_RESERVED) {
            acceptedStatus = TransferStatus.CLEARING;
        } else if (transfer.status() == TransferStatus.CLEARING
                || transfer.status() == TransferStatus.EXECUTING) {
            acceptedStatus = transfer.status();
        } else {
            audit(transfer.id(), TransferEventType.S5_RESULT_IGNORED, eventId, envelope,
                    Map.of("reason", "S5 acceptance arrived outside an executable state",
                            "current_status", transfer.status().name()));
            return;
        }
        if (!transfers.updateExternalReferenceAndStatus(
                transfer.id(), data.externalReference(), acceptedStatus, transfer.version())) {
            throw new IllegalStateException("Could not persist S5 external reference/CLEARING state");
        }
        log.info("External transfer remains non-terminal transfer={} s5_status={} external_reference={} event_id={} correlation_id={}",
                transfer.id(), data.status(), data.externalReference(), eventId, envelope.getCorrelationId());
    }

    private void queueCapture(Transfer transfer, UUID eventId,
                              MessageEnvelope envelope, ExternalTransferResultData data) {
        TransferStatus acceptedStatus;
        if (transfer.status() == TransferStatus.FUNDS_RESERVED) {
            acceptedStatus = TransferStatus.CLEARING;
        } else if (transfer.status() == TransferStatus.CLEARING
                || transfer.status() == TransferStatus.EXECUTING) {
            acceptedStatus = transfer.status();
        } else {
            audit(transfer.id(), TransferEventType.S5_RESULT_IGNORED, eventId, envelope,
                    Map.of("reason", "S5 SETTLED arrived outside CLEARING",
                            "current_status", transfer.status().name()));
            return;
        }
        if (!transfers.updateExternalReferenceAndStatus(
                transfer.id(), data.externalReference(), acceptedStatus, transfer.version())) {
            throw new IllegalStateException("Could not persist S5 settlement reference before capture");
        }

        UUID commandId = commands.enqueueCaptureFunds(transfer);
        audit(transfer.id(), TransferEventType.FUNDS_CAPTURE_REQUESTED, eventId, envelope,
                Map.of("command_message_id", commandId,
                        "operation_id", commands.operationId("s2-capture", transfer.id()),
                        "s5_external_reference", data.externalReference() == null ? "" : data.externalReference()));
    }

    private void beginRelease(Transfer transfer, UUID eventId,
                              MessageEnvelope envelope,
                              String externalReference,
                              Object reason) {
        if (transfer.status() == TransferStatus.FUNDS_RESERVED
                || transfer.status() == TransferStatus.CLEARING
                || transfer.status() == TransferStatus.EXECUTING) {
            UUID commandId = commands.enqueueReleaseFunds(transfer);

            if (!transfers.updateExternalReferenceAndStatus(
                    transfer.id(),
                    externalReference,
                    TransferStatus.COMPENSATING,
                    transfer.version()))
                throw new IllegalStateException("Could not persist S5 reference/enter COMPENSATING before S2 release");

            audit(transfer.id(), TransferEventType.FUNDS_RELEASE_REQUESTED, eventId, envelope,
                    Map.of("command_message_id", commandId,
                            "operation_id", commands.operationId("s2-release", transfer.id()),
                            "reason", reason));
            return;
        }
        audit(transfer.id(), TransferEventType.S5_RESULT_IGNORED, eventId, envelope,
                Map.of("reason", "release is not applicable to current status",
                        "current_status", transfer.status().name()));
    }

    private ExternalTransferResultData convertData(Object data) {
        if (data == null) throw new IllegalArgumentException("S5 APPLIED result requires data");
        try {
            return objectMapper.convertValue(data, ExternalTransferResultData.class);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("S5 result data does not match ExecuteExternalTransferResult.v3", ex);
        }
    }

    private static void validateImmutableTransferFacts(Transfer transfer, ExternalTransferResultData result) {
        if (result.destIban() == null
                || !result.destIban().equals(transfer.destIban()))
            throw new IllegalArgumentException("S5 result destination IBAN does not match the persisted transfer");

        if (result.amount() != transfer.amount()
                || !"IRR".equals(result.currency())
                || !transfer.currency().equals(result.currency()))
            throw new IllegalArgumentException("S5 result amount/currency does not match the persisted transfer");

        if (result.externalReference() == null
                || result.externalReference().isBlank())
            throw new IllegalArgumentException("S5 result requires a non-blank external_reference");

        if (result.updatedAt() == null)
            throw new IllegalArgumentException("S5 result requires updated_at");

        if (!java.util.Set.of(
                "ACCEPTED",
                "PROCESSING",
                "SETTLED",
                "FAILED",
                "UNKNOWN"
        ).contains(result.status()))
            throw new IllegalArgumentException("Unsupported S5 external transfer status: " + result.status());

        if (transfer.externalReference() != null
                && !transfer.externalReference().equals(result.externalReference()))
            throw new IllegalArgumentException("S5 external_reference conflicts with the previously recorded reference");
    }

    private static boolean isTerminal(TransferStatus status) {
        return status == TransferStatus.SETTLED
                || status == TransferStatus.FAILED
                || status == TransferStatus.REVERSED
                || status == TransferStatus.RISK_REJECTED;
    }

    private void validateEnvelope(UUID eventId, MessageEnvelope envelope) {
        if (eventId == null || envelope == null || envelope.getMessageId() == null
                || envelope.getTransactionId() == null || envelope.getOperationId() == null
                || envelope.getCorrelationId() == null || envelope.getCausationId() == null
                || envelope.getMessageType() == null
                || envelope.getProducer() == null || envelope.getOutcome() == null) {
            throw new IllegalArgumentException("S5 Webhook envelope and X-LabBank-Event-Id are required");
        }
        if (!eventId.equals(envelope.getMessageId())) {
            throw new IllegalArgumentException("X-LabBank-Event-Id must equal envelope.message_id");
        }
        if (!"ExecuteExternalTransferResult.v3".equals(envelope.getMessageType())
                || !"S5-STL".equals(envelope.getProducer())
                || !"3.0".equals(envelope.getSchemaVersion())) {
            throw new IllegalArgumentException("S5 Webhook message identity is not ExecuteExternalTransferResult.v3");
        }
    }

    private String payloadHash(MessageEnvelope envelope) {
        try {
            JsonNode canonical = canonicalize(objectMapper.valueToTree(envelope));
            byte[] bytes = objectMapper.writeValueAsBytes(canonical);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (Exception ex) {
            throw new IllegalStateException("Could not fingerprint S5 Webhook payload", ex);
        }
    }

    private JsonNode canonicalize(JsonNode node) {
        if (node == null || node.isValueNode()) return node;
        if (node.isArray()) {
            ArrayNode array = objectMapper.createArrayNode();
            node.forEach(child -> array.add(canonicalize(child)));
            return array;
        }
        ObjectNode sorted = objectMapper.createObjectNode();
        List<String> names = new ArrayList<>();
        node.fieldNames().forEachRemaining(names::add);
        names.sort(Comparator.naturalOrder());
        for (String name : names) sorted.set(name, canonicalize(node.get(name)));
        return sorted;
    }

    private void audit(UUID transferId, TransferEventType type, UUID eventId,
                       MessageEnvelope envelope, Object details) {
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("event_id", eventId);
            payload.put("message_id", envelope.getMessageId());
            payload.put("operation_id", envelope.getOperationId());
            payload.put("correlation_id", envelope.getCorrelationId());
            payload.put("producer", envelope.getProducer());
            payload.put("message_type", envelope.getMessageType());
            payload.put("outcome", envelope.getOutcome());
            payload.put("details", details);
            transfers.saveEvent(new TransferEvent(UUID.randomUUID(), transferId, type,
                    objectMapper.writeValueAsString(payload), OffsetDateTime.now(ZoneOffset.UTC)));
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Could not persist S5 event audit", ex);
        }
    }

    public enum Outcome { APPLIED, DUPLICATE, IGNORED }
}
