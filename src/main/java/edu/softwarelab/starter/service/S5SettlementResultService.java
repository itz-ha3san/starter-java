package edu.softwarelab.starter.service;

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
import java.util.Set;
import java.util.UUID;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import edu.softwarelab.starter.domain.S2Transport;
import edu.softwarelab.starter.domain.S2TransportSelectionRepository;
import edu.softwarelab.starter.domain.Transfer;
import edu.softwarelab.starter.domain.TransferEvent;
import edu.softwarelab.starter.domain.TransferEventType;
import edu.softwarelab.starter.domain.TransferRepository;
import edu.softwarelab.starter.domain.TransferStatus;
import edu.softwarelab.starter.messaging.MessageEnvelope;
import edu.softwarelab.starter.messaging.dto.ExternalTransferResultData;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Idempotent S5 execution-result application shared by Kafka and the
 * HTTP Webhook. The incoming event identity and transfer mutation are
 * committed in the same PostgreSQL transaction.
 *
 * <p>ExecuteExternalTransferResult reports command acceptance/execution
 * progress only. A definitive settlement result queues S2 CaptureFunds;
 * only the typed S2 CAPTURED reply sets S3 to SETTLED.
 *
 * <p>REJECTED does not prove that an earlier command attempt was not accepted.
 * Therefore it must not trigger compensation. An authoritative Inquiry result
 * is required before S3 can safely release reserved funds.
 */
@Service
public class S5SettlementResultService {

    private static final Logger log = LoggerFactory.getLogger(S5SettlementResultService.class);

    private static final String CONSUMER = "S5";

    private static final Set<String> EXECUTION_STATUSES = Set.of("ACCEPTED", "PROCESSING", "SETTLED");

    private final TransferRepository transfers;
    private final SagaCommandService commands;
    private final ObjectMapper objectMapper;
    private final S2TransportSelectionRepository transportSelections;

    @Autowired
    public S5SettlementResultService(TransferRepository transfers, SagaCommandService commands,
            ObjectMapper objectMapper, S2TransportSelectionRepository transportSelections) {
        this.transfers = transfers;
        this.commands = commands;
        this.objectMapper = objectMapper;
        this.transportSelections = transportSelections;
    }

    public S5SettlementResultService(TransferRepository transfers, SagaCommandService commands,
            ObjectMapper objectMapper) {
        this(transfers, commands, objectMapper, null);
    }

    @Transactional
    public Outcome receive(UUID eventId, MessageEnvelope envelope) {
        validateEnvelope(eventId, envelope);
        UUID transferId = envelope.getTransactionId();
        Transfer transfer = transfers.findByIdForUpdate(transferId).orElseThrow(() ->
                        new NoSuchElementException("Transfer not found: " + transferId));

        if (transfer.isInternal())
            throw new IllegalArgumentException("S5 settlement result cannot target an internal transfer");

        if (!java.util.Objects.equals(transfer.correlationId(), envelope.getCorrelationId()))
            throw new IllegalArgumentException("S5 result correlation_id does not match the transfer");

        if (!commands.operationId("s5-external-transfer", transferId).equals(envelope.getOperationId())
                || !commands.messageId("s5-external-transfer", transferId).equals(envelope.getCausationId()))

            throw new IllegalArgumentException("S5 result operation_id/causation_id does not match "
                    + "the persisted external-transfer step");

        String outcome = envelope.getOutcome();
        boolean hasData = envelope.getData() != null;
        boolean hasError = envelope.getError() != null;

        if ("APPLIED".equals(outcome) && (!hasData || hasError))
            throw new IllegalArgumentException("S5 APPLIED result requires data and must not contain error");

        if (("REJECTED".equals(outcome) || "UNKNOWN".equals(outcome)) && (!hasError || hasData))
            throw new IllegalArgumentException("S5 REJECTED/UNKNOWN result requires error and must not contain data");

        if ("PENDING".equals(outcome) && (hasData || hasError))
            throw new IllegalArgumentException("S5 PENDING result must not contain data or error");

        if (!Set.of("APPLIED", "REJECTED", "UNKNOWN", "PENDING").contains(outcome))
            throw new IllegalArgumentException("Unsupported S5 result outcome: " + outcome);

        String payloadHash = payloadHash(envelope);
        boolean firstDelivery = transfers.registerProcessedEvent(CONSUMER, eventId, transferId, payloadHash);

        if (!firstDelivery) {
            log.info("Duplicate S5 event ignored transfer={} event_id={} correlation_id={}", transferId, eventId,
                    envelope.getCorrelationId());
            return Outcome.DUPLICATE;
        }

        if (isTerminal(transfer.status())) {
            audit(transferId, TransferEventType.S5_RESULT_IGNORED, eventId, envelope,
                    Map.of("reason", "transfer is already terminal", "current_status", transfer.status().name()));
            return Outcome.IGNORED;
        }

        /*
         * UNKNOWN and PENDING are non-final outcomes.
         * They must never trigger CaptureFunds or ReleaseFunds.
         */
        if ("UNKNOWN".equals(outcome) || "PENDING".equals(outcome)) {
            audit(transferId, TransferEventType.S5_RESULT_RECEIVED, eventId, envelope,
                    Map.of("result", outcome, "action", "keep_non_terminal_state"));
            return Outcome.APPLIED;
        }

        /*
         * REJECTED only means this command was rejected.
         * It does not prove that an earlier attempt was not accepted.
         *
         * Therefore we must wait for an authoritative Inquiry result
         * before considering compensation.
         */
        if ("REJECTED".equals(outcome)) {
            audit(transferId, TransferEventType.S5_RESULT_RECEIVED, eventId, envelope,
                    Map.of("result", "REJECTED", "action", "await_authoritative_inquiry", "error", envelope.getError()));

            log.warn("S5 rejected this command; awaiting authoritative inquiry "
                            + "before compensation transfer={} event_id={}",
                    transferId,
                    eventId);

            return Outcome.APPLIED;
        }

        if (!"APPLIED".equals(outcome))
            throw new IllegalArgumentException("Unsupported S5 result outcome: " + outcome);

        ExternalTransferResultData data = convertData(envelope.getData());
        validateImmutableTransferFacts(transfer, data);

        Map<String, Object> details = new LinkedHashMap<>();
        details.put("status", data.status());
        details.put("external_reference", data.externalReference());
        details.put("updated_at", data.updatedAt());
        details.put("event_id", eventId);

        audit(transferId, TransferEventType.S5_RESULT_RECEIVED, eventId, envelope, details);

        switch (data.status()) {
            case "ACCEPTED", "PROCESSING" -> markClearing(transfer, eventId, envelope, data);
            case "SETTLED" -> {
                if (!awaitingS5FinalDecision(transfer.status())) {
                    audit(transferId, TransferEventType.S5_RESULT_IGNORED, eventId, envelope,
                            Map.of("reason", "S5 settlement arrived outside the external-settlement decision window",
                                    "current_status",
                                    transfer.status().name()));

                    return Outcome.IGNORED;
                }

                if (!claimFinalDecision(transfer, "SETTLED", eventId, payloadHash, envelope))
                    return Outcome.IGNORED;
                queueCapture(transfer, eventId, envelope, data);
            }

            default -> throw new IllegalArgumentException("Unsupported ExecuteExternalTransferResult.v3 status: "
                            + data.status());
        }

        return Outcome.APPLIED;
    }

    private static boolean awaitingS5FinalDecision(TransferStatus status) {
        return status == TransferStatus.FUNDS_RESERVED || status == TransferStatus.CLEARING
                || status == TransferStatus.EXECUTING;
    }

    private boolean claimFinalDecision(Transfer transfer, String decision, UUID eventId, String payloadHash,
                                       MessageEnvelope envelope) {
        TransferRepository.S5FinalDecisionRegistration registration = transfers.registerS5FinalDecision(transfer.id(),
                decision,
                eventId,
                payloadHash);

        if (registration == TransferRepository.S5FinalDecisionRegistration.RECORDED)
            return true;

        String reason = registration == TransferRepository.S5FinalDecisionRegistration.ALREADY_RECORDED
                        ? "an S5 final decision was already recorded for this transfer"
                        : "a conflicting S5 final decision was already recorded; first decision remains authoritative";

        audit(transfer.id(), TransferEventType.S5_RESULT_IGNORED, eventId, envelope,
                Map.of("reason", reason, "incoming_decision", decision));

        log.warn("S5 final decision ignored transfer={} incoming={} registration={} event_id={} correlation_id={}",
                transfer.id(), decision, registration, eventId, envelope.getCorrelationId());
        return false;
    }

    private void markClearing(Transfer transfer, UUID eventId, MessageEnvelope envelope, ExternalTransferResultData data)
    {
        TransferStatus acceptedStatus;
        if (transfer.status() == TransferStatus.FUNDS_RESERVED)
            acceptedStatus = TransferStatus.CLEARING;
        else if (transfer.status() == TransferStatus.CLEARING || transfer.status() == TransferStatus.EXECUTING)
            acceptedStatus = transfer.status();
        else {
            audit(transfer.id(), TransferEventType.S5_RESULT_IGNORED, eventId, envelope,
                    Map.of("reason", "S5 acceptance arrived outside an executable state",
                            "current_status", transfer.status().name()));

            return;
        }

        if (!transfers.updateExternalReferenceAndStatus(transfer.id(), data.externalReference(), acceptedStatus,
                transfer.version()))
            throw new IllegalStateException("Could not persist S5 external reference/CLEARING state");

        log.info(
                "External transfer remains non-terminal transfer={} s5_status={} external_reference={} event_id={} correlation_id={}",
                transfer.id(), data.status(), data.externalReference(), eventId, envelope.getCorrelationId());
    }

    private void queueCapture(Transfer transfer, UUID eventId, MessageEnvelope envelope, ExternalTransferResultData data) {
        TransferStatus acceptedStatus;

        if (transfer.status() == TransferStatus.FUNDS_RESERVED)
            acceptedStatus = TransferStatus.CLEARING;
        else if (transfer.status() == TransferStatus.CLEARING || transfer.status() == TransferStatus.EXECUTING)
            acceptedStatus = transfer.status();
        else {
            audit(transfer.id(), TransferEventType.S5_RESULT_IGNORED, eventId, envelope,
                    Map.of("reason", "S5 SETTLED arrived outside CLEARING",
                            "current_status", transfer.status().name()));

            return;
        }

        if (!transfers.updateExternalReferenceAndStatus(transfer.id(), data.externalReference(), acceptedStatus,
                transfer.version()))
            throw new IllegalStateException("Could not persist S5 settlement reference before capture");

        if (transportSelections != null
                && transportSelections.findOrDefaultKafka(transfer.id()) == S2Transport.REST) {
            audit(transfer.id(), TransferEventType.S5_RESULT_RECEIVED, eventId, envelope,
                    Map.of("action", "REST_COORDINATOR_WILL_CAPTURE",
                            "s5_external_reference", data.externalReference() == null ? "" : data.externalReference()));
            return;
        }

        UUID commandId = commands.enqueueCaptureFunds(transfer);
        audit(transfer.id(), TransferEventType.FUNDS_CAPTURE_REQUESTED, eventId, envelope,
                Map.of("command_message_id", commandId, "operation_id", commands.operationId("s2-capture", transfer.id()),
                        "s5_external_reference",
                        data.externalReference() == null ? "" : data.externalReference()));
    }

    private ExternalTransferResultData convertData(Object data) {
        if (data == null)
            throw new IllegalArgumentException("S5 APPLIED result requires data");

        try {
            return objectMapper.convertValue(data, ExternalTransferResultData.class);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("S5 result data does not match ExecuteExternalTransferResult.v3", ex);
        }
    }

    private static void validateImmutableTransferFacts(Transfer transfer, ExternalTransferResultData result) {
        if (!EXECUTION_STATUSES.contains(result.status()))
            throw new IllegalArgumentException("Unsupported ExecuteExternalTransferResult.v3 status: " + result.status());

        if (result.externalReference() == null || result.externalReference().isBlank() || result.updatedAt() == null
                || result.amount() != transfer.amount() || !"IRR".equals(result.currency())
                || !java.util.Objects.equals(result.destIban(), transfer.destIban())
                || (transfer.externalReference() != null
                    && !transfer.externalReference().equals(result.externalReference())))
            throw new IllegalArgumentException(
                    "S5 result does not match the persisted transfer intent or changed its stable external reference");
    }

    private static boolean isTerminal(TransferStatus status) {
        return status == TransferStatus.SETTLED || status == TransferStatus.FAILED || status == TransferStatus.REVERSED
                || status == TransferStatus.RISK_REJECTED;
    }

    private void validateEnvelope(UUID eventId, MessageEnvelope envelope) {
        if (eventId == null || envelope == null || envelope.getMessageId() == null || envelope.getTransactionId() == null
                || envelope.getOperationId() == null || envelope.getCorrelationId() == null
                || envelope.getCausationId() == null || envelope.getOccurredAt() == null
                || envelope.getMessageType() == null || envelope.getProducer() == null
                || envelope.getOutcome() == null)
            throw new IllegalArgumentException("S5 Webhook envelope and X-LabBank-Event-Id are required");

        if (!eventId.equals(envelope.getMessageId()))
            throw new IllegalArgumentException("X-LabBank-Event-Id must equal envelope.message_id");

        if (!"ExecuteExternalTransferResult.v3".equals(envelope.getMessageType())
                || !"S5-STL".equals(envelope.getProducer()) || !"3.0".equals(envelope.getSchemaVersion()))
            throw new IllegalArgumentException("S5 Webhook message identity is not ExecuteExternalTransferResult.v3");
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
        if (node == null || node.isValueNode())
            return node;

        if (node.isArray()) {
            ArrayNode array = objectMapper.createArrayNode();
            node.forEach(child -> array.add(canonicalize(child)));
            return array;
        }

        ObjectNode sorted = objectMapper.createObjectNode();
        List<String> names = new ArrayList<>();
        node.fieldNames().forEachRemaining(names::add);
        names.sort(Comparator.naturalOrder());

        for (String name : names)
            sorted.set(name, canonicalize(node.get(name)));
        return sorted;
    }

    private void audit(UUID transferId, TransferEventType type, UUID eventId, MessageEnvelope envelope, Object details)
    {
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
                    objectMapper.writeValueAsString(payload),
                    OffsetDateTime.now(ZoneOffset.UTC)));

        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Could not persist S5 event audit", ex);
        }
    }

    public enum Outcome {
        APPLIED,
        DUPLICATE,
        IGNORED
    }
}