package edu.softwarelab.starter.service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.UUID;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import edu.softwarelab.starter.domain.S5InquiryRepository;
import edu.softwarelab.starter.domain.S5InquiryRepository.InquiryAttempt;
import edu.softwarelab.starter.domain.Transfer;
import edu.softwarelab.starter.domain.TransferEvent;
import edu.softwarelab.starter.domain.TransferEventType;
import edu.softwarelab.starter.domain.TransferRepository;
import edu.softwarelab.starter.domain.TransferStatus;
import edu.softwarelab.starter.domain.S2TransferTransportRepository;
import edu.softwarelab.starter.domain.S2TransferTransportRepository.Transport;
import org.springframework.beans.factory.annotation.Autowired;
import edu.softwarelab.starter.messaging.MessageEnvelope;
import edu.softwarelab.starter.messaging.dto.ExternalTransferResultData;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class S5InquiryResultService {

    private static final Logger log = LoggerFactory.getLogger(S5InquiryResultService.class);
    private static final String CONSUMER = "S5";
    private static final Set<String> SNAPSHOT_STATUSES =
            Set.of("ACCEPTED", "PROCESSING", "SETTLED", "FAILED", "UNKNOWN");

    private final TransferRepository transfers;
    private final S5InquiryRepository inquiries;
    private final SagaCommandService commands;
    private final ObjectMapper objectMapper;
    private final S2TransferTransportRepository transports;

    @Autowired
    public S5InquiryResultService(TransferRepository transfers, S5InquiryRepository inquiries,
                                  SagaCommandService commands, ObjectMapper objectMapper,
                                  S2TransferTransportRepository transports) {
        this.transfers = transfers;
        this.inquiries = inquiries;
        this.commands = commands;
        this.objectMapper = objectMapper;
        this.transports = transports;
    }

    /** Backward-compatible constructor for Kafka-focused tests. */
    public S5InquiryResultService(TransferRepository transfers, S5InquiryRepository inquiries,
                                  SagaCommandService commands, ObjectMapper objectMapper) {
        this(transfers, inquiries, commands, objectMapper, null);
    }

    @Transactional
    public Outcome receive(MessageEnvelope envelope) {
        validateEnvelope(envelope);

        InquiryAttempt attempt = inquiries.findAttempt(envelope.getOperationId())
                .orElseThrow(() -> new IllegalArgumentException("S5 inquiry result references an unknown operation_id"));

        if (!attempt.transferId().equals(envelope.getTransactionId())
                || !attempt.messageId().equals(envelope.getCausationId()))
            throw new IllegalArgumentException("S5 inquiry result does not match its persisted command identity");

        Transfer transfer = transfers.findByIdForUpdate(envelope.getTransactionId())
                .orElseThrow(() -> new NoSuchElementException("Transfer not found: " + envelope.getTransactionId()));

        if (transfer.isInternal() || !java.util.Objects.equals(transfer.correlationId(), envelope.getCorrelationId()))
            throw new IllegalArgumentException("S5 inquiry result does not match the external transfer");

        validateOutcome(envelope);

        String payload = serialize(envelope);
        String payloadHash = sha256(payload);

        boolean firstDelivery = transfers.registerProcessedEvent(CONSUMER, envelope.getMessageId(),
                transfer.id(), payloadHash);

        if (!firstDelivery) {
            log.info("Duplicate S5 inquiry result ignored transfer={} event_id={}",
                    transfer.id(), envelope.getMessageId());
            return Outcome.DUPLICATE;
        }

        if (!inquiries.recordResult(envelope.getOperationId(), envelope.getMessageId(), payload)) {
            audit(transfer.id(), TransferEventType.S5_RESULT_IGNORED, envelope,
                    Map.of("reason", "inquiry operation already received a result"));
            return Outcome.IGNORED;
        }

        if (!awaitingFinalDecision(transfer.status())) {
            inquiries.complete(transfer.id());

            audit(transfer.id(), TransferEventType.S5_RESULT_IGNORED, envelope,
                    Map.of("reason", "transfer is no longer awaiting an S5 final decision",
                            "current_status", transfer.status().name()));

            return Outcome.IGNORED;
        }

        if (!"APPLIED".equals(envelope.getOutcome())) {
            audit(transfer.id(), TransferEventType.S5_RESULT_RECEIVED, envelope,
                    Map.of("result", envelope.getOutcome(),
                            "error", envelope.getError() == null
                                    ? Map.of() : envelope.getError(),
                            "action", "keep_non_terminal_and_continue_polling"));
            return Outcome.APPLIED;
        }

        ExternalTransferResultData snapshot = convertData(envelope.getData());
        validateSnapshot(transfer, snapshot);

        if (inquiries.isSnapshotOlder(transfer.id(), snapshot.updatedAt())) {
            audit(transfer.id(), TransferEventType.S5_RESULT_IGNORED, envelope,
                    Map.of("reason", "stale inquiry snapshot",
                            "snapshot_updated_at", snapshot.updatedAt()));
            return Outcome.IGNORED;
        }

        inquiries.updateSnapshotTime(transfer.id(), snapshot.updatedAt());

        audit(transfer.id(), TransferEventType.S5_RESULT_RECEIVED, envelope,
                Map.of("status", snapshot.status(),
                        "external_reference", snapshot.externalReference(),
                        "updated_at", snapshot.updatedAt(),
                        "source", "AUTHORITATIVE_INQUIRY"));

        switch (snapshot.status()) {
            case "ACCEPTED", "PROCESSING", "UNKNOWN" -> preserveNonTerminalState(transfer, envelope, snapshot);
            case "SETTLED" -> applySettled(transfer, envelope, snapshot, payloadHash);
            case "FAILED" -> applyFailed(transfer, envelope, snapshot, payloadHash);
            default -> throw new IllegalArgumentException("Unsupported S5 inquiry snapshot status: " + snapshot.status());
        }

        return Outcome.APPLIED;
    }

    private void preserveNonTerminalState(Transfer transfer, MessageEnvelope envelope,
                                          ExternalTransferResultData snapshot) {
        TransferStatus nextStatus = clearingStatus(transfer.status());

        if (!transfers.updateExternalReferenceAndStatus(transfer.id(), snapshot.externalReference(),
                nextStatus, transfer.version()))
            throw new IllegalStateException("Could not persist non-terminal S5 inquiry snapshot");

        // Tracking remains ACTIVE. The next inquiry is already scheduled
        // durably by the scheduler/outbox transaction.
    }

    private void applySettled(Transfer transfer, MessageEnvelope envelope,
                              ExternalTransferResultData snapshot, String payloadHash) {

        if (!awaitingFinalDecision(transfer.status())) {
            inquiries.complete(transfer.id());

            audit(transfer.id(), TransferEventType.S5_RESULT_IGNORED, envelope,
                    Map.of("reason", "SETTLED arrived outside the external decision window",
                            "current_status", transfer.status().name()));
            return;
        }

        if (!claimFinalDecision(transfer, "SETTLED", envelope, payloadHash)) {
            inquiries.complete(transfer.id());
            return;
        }

        TransferStatus nextStatus = clearingStatus(transfer.status());

        if (!transfers.updateExternalReferenceAndStatus(
                transfer.id(), snapshot.externalReference(), nextStatus, transfer.version()))
            throw new IllegalStateException("Could not persist S5 settlement reference before capture");

        if (transports != null && transports.findOrDefaultKafka(transfer.id()) == Transport.REST) {
            audit(transfer.id(), TransferEventType.FUNDS_CAPTURE_REQUESTED, envelope,
                    Map.of("transport", "S2_REST",
                            "action", "rest_saga_coordinator_will_capture",
                            "s5_external_reference", snapshot.externalReference()));
            inquiries.complete(transfer.id());
            return;
        }

        UUID commandId = commands.enqueueCaptureFunds(transfer);

        audit(transfer.id(), TransferEventType.FUNDS_CAPTURE_REQUESTED, envelope,
                Map.of("command_message_id", commandId,
                        "operation_id", commands.operationId("s2-capture", transfer.id()),
                        "s5_external_reference", snapshot.externalReference()));

        inquiries.complete(transfer.id());
    }

    private void applyFailed(Transfer transfer, MessageEnvelope envelope,
                             ExternalTransferResultData snapshot, String payloadHash) {

        if (!awaitingFinalDecision(transfer.status())) {
            inquiries.complete(transfer.id());

            audit(transfer.id(), TransferEventType.S5_RESULT_IGNORED, envelope,
                    Map.of("reason", "FAILED arrived outside the external decision window",
                            "current_status", transfer.status().name()));
            return;
        }

        if (!claimFinalDecision(transfer, "FAILED", envelope, payloadHash)) {
            inquiries.complete(transfer.id());
            return;
        }

        if (!transfers.updateExternalReferenceAndStatus(
                transfer.id(), snapshot.externalReference(),
                TransferStatus.COMPENSATING, transfer.version()))
            throw new IllegalStateException("Could not persist COMPENSATING after authoritative S5 FAILED snapshot");

        if (transports != null && transports.findOrDefaultKafka(transfer.id()) == Transport.REST) {
            audit(transfer.id(), TransferEventType.FUNDS_RELEASE_REQUESTED, envelope,
                    Map.of("transport", "S2_REST",
                            "action", "rest_saga_coordinator_will_release",
                            "reason", "S5 authoritative inquiry confirmed terminal FAILED",
                            "s5_external_reference", snapshot.externalReference()));
            inquiries.complete(transfer.id());
            return;
        }

        UUID commandId = commands.enqueueReleaseFunds(transfer);

        audit(transfer.id(), TransferEventType.FUNDS_RELEASE_REQUESTED, envelope,
                Map.of("command_message_id", commandId,
                        "operation_id", commands.operationId("s2-release", transfer.id()),
                        "reason", "S5 authoritative inquiry confirmed terminal FAILED",
                        "s5_external_reference", snapshot.externalReference()));

        inquiries.complete(transfer.id());
    }

    private boolean claimFinalDecision(Transfer transfer, String decision,
                                       MessageEnvelope envelope, String payloadHash) {

        TransferRepository.S5FinalDecisionRegistration registration =
                transfers.registerS5FinalDecision(transfer.id(), decision, envelope.getMessageId(), payloadHash);

        if (registration == TransferRepository.S5FinalDecisionRegistration.RECORDED)
            return true;

        audit(transfer.id(), TransferEventType.S5_RESULT_IGNORED, envelope,
                Map.of("reason", "S5 final decision already recorded",
                        "incoming_decision", decision,
                        "registration", registration.name()));

        log.warn("S5 inquiry final decision ignored transfer={} decision={} registration={}",
                transfer.id(), decision, registration);

        return false;
    }

    private static TransferStatus clearingStatus(TransferStatus current) {
        if (current == TransferStatus.FUNDS_RESERVED)
            return TransferStatus.CLEARING;
        if (current == TransferStatus.CLEARING || current == TransferStatus.EXECUTING)
            return current;
        throw new IllegalStateException("Transfer is not awaiting an S5 decision: " + current);
    }

    private static boolean awaitingFinalDecision(TransferStatus status) {
        return status == TransferStatus.FUNDS_RESERVED || status == TransferStatus.CLEARING
                || status == TransferStatus.EXECUTING;
    }

    private static boolean isTerminal(TransferStatus status) {
        return status == TransferStatus.SETTLED || status == TransferStatus.FAILED
                || status == TransferStatus.REVERSED || status == TransferStatus.RISK_REJECTED;
    }

    private void validateEnvelope(MessageEnvelope envelope) {
        if (envelope == null
                || envelope.getMessageId() == null
                || envelope.getTransactionId() == null
                || envelope.getCorrelationId() == null
                || envelope.getOperationId() == null
                || envelope.getCausationId() == null
                || envelope.getOccurredAt() == null
                || envelope.getOutcome() == null)
            throw new IllegalArgumentException("Incomplete S5 inquiry result envelope");

        if (!"3.0".equals(envelope.getSchemaVersion())
                || !"S5-STL".equals(envelope.getProducer())
                || !"InquireExternalTransferResult.v3".equals(envelope.getMessageType()))
            throw new IllegalArgumentException("Unexpected S5 inquiry result producer, schema_version or message_type");
    }

    private static void validateOutcome(MessageEnvelope envelope) {
        boolean hasData = envelope.getData() != null;
        boolean hasError = envelope.getError() != null;

        switch (envelope.getOutcome()) {
            case "APPLIED" -> {
                if (!hasData || hasError)
                    throw new IllegalArgumentException("S5 inquiry APPLIED requires data and forbids error");
            }
            case "REJECTED", "UNKNOWN" -> {
                if (!hasError || hasData)
                    throw new IllegalArgumentException("S5 inquiry REJECTED/UNKNOWN requires error and forbids data");
            }
            case "PENDING" -> {
                if (hasData || hasError)
                    throw new IllegalArgumentException("S5 inquiry PENDING must not contain data or error");
            }
            default -> throw new IllegalArgumentException("Unsupported S5 inquiry outcome: " + envelope.getOutcome());
        }
    }

    private ExternalTransferResultData convertData(Object data) {
        try {
            return objectMapper.convertValue(data, ExternalTransferResultData.class);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("S5 inquiry data does not match ExternalTransferSnapshot", ex);
        }
    }

    private static void validateSnapshot(Transfer transfer, ExternalTransferResultData snapshot) {
        if (snapshot.status() == null
                || !SNAPSHOT_STATUSES.contains(snapshot.status())
                || snapshot.externalReference() == null
                || snapshot.externalReference().isBlank()
                || snapshot.updatedAt() == null
                || snapshot.amount() != transfer.amount()
                || !"IRR".equals(snapshot.currency())
                || !transfer.destIban().equals(snapshot.destIban())
                || (transfer.externalReference() != null
                && !transfer.externalReference().equals(snapshot.externalReference())))
            throw new IllegalArgumentException("S5 inquiry snapshot does not match the persisted transfer intent");
    }

    private String serialize(MessageEnvelope envelope) {
        try {
            return objectMapper.writeValueAsString(envelope);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Could not serialize S5 inquiry result", ex);
        }
    }

    private static String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(digest);
        } catch (Exception ex) {
            throw new IllegalStateException("SHA-256 is unavailable", ex);
        }
    }

    private void audit(UUID transferId, TransferEventType type, MessageEnvelope envelope, Object details) {
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("message_id", envelope.getMessageId());
            payload.put("operation_id", envelope.getOperationId());
            payload.put("correlation_id", envelope.getCorrelationId());
            payload.put("causation_id", envelope.getCausationId());
            payload.put("message_type", envelope.getMessageType());
            payload.put("outcome", envelope.getOutcome());
            payload.put("details", details);

            transfers.saveEvent(new TransferEvent(UUID.randomUUID(), transferId, type,
                    objectMapper.writeValueAsString(payload), OffsetDateTime.now(ZoneOffset.UTC)));
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Could not serialize S5 inquiry audit event", ex);
        }
    }

    public enum Outcome {
        APPLIED,
        DUPLICATE,
        IGNORED
    }
}
