package edu.softwarelab.starter.service;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.UUID;
import java.util.Objects;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import edu.softwarelab.starter.domain.Transfer;
import edu.softwarelab.starter.domain.TransferEvent;
import edu.softwarelab.starter.domain.TransferEventType;
import edu.softwarelab.starter.domain.TransferRepository;
import edu.softwarelab.starter.domain.TransferStatus;
import edu.softwarelab.starter.messaging.MessageEnvelope;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Consumes typed S2 Ledger acknowledgements defined by asyncapi/asyncS2.yaml.
 * The broker delivery is at-least-once; message_id is recorded in the same
 * transaction as the state transition and next outbox command.
 */
@Service
public class S2SettlementResultService {
    private static final Logger log = LoggerFactory.getLogger(S2SettlementResultService.class);

    public static final String TOPIC = "lab.s2.s3.event.operation-result.v3";
    public static final String GROUP_ID = "s3-payment-service";

    private final TransferRepository transfers;
    private final SagaCommandService commands;
    private final S2CommandPublisher s2Commands;
    private final ObjectMapper objectMapper;

    public S2SettlementResultService(TransferRepository transfers,
                            SagaCommandService commands,
                            S2CommandPublisher s2Commands,
                            ObjectMapper objectMapper) {
        this.transfers = transfers;
        this.commands = commands;
        this.s2Commands = s2Commands;
        this.objectMapper = objectMapper;
    }

    @Transactional
    public void apply(MessageEnvelope envelope) {
        if (envelope == null || envelope.getMessageId() == null
                || envelope.getTransactionId() == null || envelope.getOperationId() == null
                || envelope.getMessageType() == null || envelope.getOutcome() == null
                || envelope.getCorrelationId() == null || envelope.getCausationId() == null) {
            throw new IllegalArgumentException("S2 result envelope is incomplete");
        }
        if (!"3.0".equals(envelope.getSchemaVersion()) || !"S2-LDG".equals(envelope.getProducer())) {
            throw new IllegalArgumentException("S2 result producer/schema_version does not match the S2 contract");
        }

        UUID transferId = envelope.getTransactionId();
        String expectedStep = expectedStep(envelope.getMessageType());
        if (expectedStep == null) {
            throw new IllegalArgumentException("Unknown S2 result message_type: " + envelope.getMessageType());
        }
        UUID expectedOperationId = commands.operationId(expectedStep, transferId);
        UUID expectedCommandId = commands.messageId(expectedStep, transferId);
        if (!expectedOperationId.equals(envelope.getOperationId())
                || !expectedCommandId.equals(envelope.getCausationId())) {
            throw new IllegalArgumentException("S2 result operation_id/causation_id does not match the persisted saga step");
        }

        String outcome = envelope.getOutcome();
        boolean hasData = envelope.getData() != null;
        boolean hasError = envelope.getError() != null;
        if ("APPLIED".equals(outcome) && (!hasData || hasError)) {
            throw new IllegalArgumentException("S2 APPLIED result requires data and must not contain error");
        }
        if (("REJECTED".equals(outcome) || "UNKNOWN".equals(outcome)) && (!hasError || hasData)) {
            throw new IllegalArgumentException("S2 REJECTED/UNKNOWN result requires error and must not contain data");
        }
        if ("PENDING".equals(outcome) && (hasData || hasError)) {
            throw new IllegalArgumentException("S2 PENDING result must not contain data or error");
        }
        if (!java.util.Set.of("APPLIED", "REJECTED", "UNKNOWN", "PENDING").contains(outcome)) {
            throw new IllegalArgumentException("Unsupported S2 result outcome: " + outcome);
        }

        Transfer transfer = transfers.findByIdForUpdate(transferId).orElse(null);
        if (transfer == null) {
            log.warn("Ignoring S2 result for unknown transfer={} message_id={}",
                    transferId, envelope.getMessageId());
            return;
        }
        if (!Objects.equals(transfer.correlationId(), envelope.getCorrelationId())) {
            throw new IllegalArgumentException("S2 result correlation_id does not match the transfer");
        }
        if (!transfers.registerProcessedMessage("S2", envelope.getMessageId(), transferId)) {
            log.info("Duplicate S2 result ignored transfer={} message_id={}",
                    transferId, envelope.getMessageId());
            return;
        }

        if ("UNKNOWN".equals(outcome) || "PENDING".equals(outcome)) {
            audit(transferId, TransferEventType.S2_RESULT_UNKNOWN, envelope,
                    Map.of("reason", "S2 has not confirmed a durable financial effect"));
            log.warn("S2 result is not definitive transfer={} type={} outcome={} status={}",
                    transferId, envelope.getMessageType(), outcome, transfer.status());
            return;
        }
        if ("REJECTED".equals(outcome)) {
            handleRejected(transfer, envelope);
            return;
        }

        String status = dataStatus(envelope);
        switch (envelope.getMessageType()) {
            case "HoldFundsResult.v3" -> handleHoldApplied(transfer, envelope, status);
            case "ExecuteInternalTransferResult.v3" ->
                    handleInternalApplied(transfer, envelope, status);
            case "CaptureFundsResult.v3" -> handleCaptureApplied(transfer, envelope, status);
            case "ReleaseFundsResult.v3" -> handleReleaseApplied(transfer, envelope, status);
            default -> throw new IllegalArgumentException(
                    "No S2 handler registered for " + envelope.getMessageType());
        }
    }

    private void handleHoldApplied(Transfer transfer, MessageEnvelope envelope, String status) {
        if (!"HELD".equals(status)) {
            throw new IllegalArgumentException("S2 HoldFundsResult APPLIED must contain status=HELD");
        }
        if (transfer.status() != TransferStatus.HOLDING) {
            audit(transfer.id(), TransferEventType.S2_RESULT_UNKNOWN, envelope,
                    Map.of("reason", "stale hold result ignored", "current_status", transfer.status().name()));
            return;
        }
        if (!transfers.updateStatus(transfer.id(), TransferStatus.FUNDS_RESERVED, transfer.version())) {
            throw new IllegalStateException("Could not persist S2 HELD result for " + transfer.id());
        }
        audit(transfer.id(), TransferEventType.FUNDS_HELD, envelope,
                Map.of("ledger_status", "HELD", "next_status", TransferStatus.FUNDS_RESERVED.name()));

        if (transfer.isInternal()) {
            UUID commandId = s2Commands.publishExecuteInternalTransfer(transfer);
            audit(transfer.id(), TransferEventType.TRANSFER_EXECUTION_REQUESTED, envelope,
                    Map.of("command_message_id", commandId, "operation_id",
                            commands.operationId("s2-internal-transfer", transfer.id())));
        } else {
            // The S5 instruction is durable in the outbox before we expose CLEARING.
            // From this point the result is asynchronous; an S5 delay must not keep
            // the transfer in FUNDS_RESERVED or cause the HTTP request to wait.
            UUID commandId = commands.enqueueExternalTransfer(transfer);
            Transfer reserved = transfers.findByIdForUpdate(transfer.id())
                    .orElseThrow(() -> new IllegalStateException(
                            "Transfer disappeared after S2 HELD confirmation: " + transfer.id()));
            if (!transfers.updateStatus(
                    reserved.id(), TransferStatus.CLEARING, reserved.version())) {
                throw new IllegalStateException(
                        "Could not persist CLEARING after queuing the S5 settlement command");
            }
            audit(transfer.id(), TransferEventType.TRANSFER_EXECUTION_REQUESTED, envelope,
                    Map.of("command_message_id", commandId,
                            "operation_id", commands.operationId("s5-external-transfer", transfer.id()),
                            "next_status", TransferStatus.CLEARING.name()));
        }
    }

    private void handleInternalApplied(Transfer transfer, MessageEnvelope envelope, String status) {
        if (!"INTERNAL_TRANSFERRED".equals(status)) {
            throw new IllegalArgumentException(
                    "S2 ExecuteInternalTransferResult APPLIED must contain INTERNAL_TRANSFERRED");
        }
        if (transfer.status() != TransferStatus.FUNDS_RESERVED) {
            audit(transfer.id(), TransferEventType.S2_RESULT_UNKNOWN, envelope,
                    Map.of("reason", "stale internal-transfer result ignored",
                            "current_status", transfer.status().name()));
            return;
        }
        if (!transfers.updateStatus(transfer.id(), TransferStatus.SETTLED, transfer.version())) {
            throw new IllegalStateException("Could not persist S2 internal-transfer result");
        }
        audit(transfer.id(), TransferEventType.TRANSFER_SETTLED, envelope,
                Map.of("ledger_status", status, "next_status", TransferStatus.SETTLED.name()));
    }

    private void handleCaptureApplied(Transfer transfer, MessageEnvelope envelope, String status) {
        if (!"CAPTURED".equals(status)) {
            throw new IllegalArgumentException("S2 CaptureFundsResult APPLIED must contain CAPTURED");
        }
        if (transfer.status() != TransferStatus.CLEARING
                && transfer.status() != TransferStatus.EXECUTING) {
            audit(transfer.id(), TransferEventType.S2_RESULT_UNKNOWN, envelope,
                    Map.of("reason", "stale capture result ignored",
                            "current_status", transfer.status().name()));
            return;
        }
        if (!transfers.updateStatus(transfer.id(), TransferStatus.SETTLED, transfer.version())) {
            throw new IllegalStateException("Could not persist S2 CAPTURED result");
        }
        audit(transfer.id(), TransferEventType.FUNDS_CAPTURED, envelope,
                Map.of("ledger_status", "CAPTURED", "next_status", TransferStatus.SETTLED.name()));
        audit(transfer.id(), TransferEventType.TRANSFER_SETTLED, envelope,
                Map.of("final_status", TransferStatus.SETTLED.name()));
    }

    private void handleReleaseApplied(Transfer transfer, MessageEnvelope envelope, String status) {
        if (!"RELEASED".equals(status)) {
            throw new IllegalArgumentException("S2 ReleaseFundsResult APPLIED must contain RELEASED");
        }
        if (transfer.status() != TransferStatus.COMPENSATING) {
            audit(transfer.id(), TransferEventType.S2_RESULT_UNKNOWN, envelope,
                    Map.of("reason", "release result received outside compensation",
                            "current_status", transfer.status().name()));
            return;
        }
        if (!transfers.updateStatus(transfer.id(), TransferStatus.FAILED, transfer.version())) {
            throw new IllegalStateException("Could not persist S2 RELEASED result");
        }
        audit(transfer.id(), TransferEventType.FUNDS_RELEASED, envelope,
                Map.of("ledger_status", "RELEASED", "next_status", TransferStatus.FAILED.name()));
        audit(transfer.id(), TransferEventType.TRANSFER_FAILED, envelope,
                Map.of("reason", "S5 did not settle and S2 confirmed the hold was released"));
    }

    private void handleRejected(Transfer transfer, MessageEnvelope envelope) {
        switch (envelope.getMessageType()) {
            case "HoldFundsResult.v3" -> {
                if (transfer.status() == TransferStatus.HOLDING) {
                    if (!transfers.updateStatus(transfer.id(), TransferStatus.FAILED, transfer.version())) {
                        throw new IllegalStateException("Could not persist rejected S2 hold");
                    }
                    audit(transfer.id(), TransferEventType.TRANSFER_FAILED, envelope,
                            Map.of("reason", "S2 definitively rejected HoldFunds; no funds were reserved"));
                }
            }
            case "ExecuteInternalTransferResult.v3" -> {
                if (transfer.status() == TransferStatus.FUNDS_RESERVED) {
                    UUID commandId = s2Commands.publishReleaseFunds(transfer);
                    if (!transfers.updateStatus(transfer.id(), TransferStatus.COMPENSATING, transfer.version())) {
                        throw new IllegalStateException("Could not start compensation after internal transfer rejection");
                    }
                    audit(transfer.id(), TransferEventType.FUNDS_RELEASE_REQUESTED, envelope,
                            Map.of("command_message_id", commandId,
                                    "reason", "S2 rejected internal transfer after hold"));
                }
            }
            case "CaptureFundsResult.v3" -> audit(transfer.id(),
                    TransferEventType.COMPENSATION_STUCK, envelope,
                    Map.of("reason", "S2 did not confirm capture after S5 settlement; do not release automatically"));
            case "ReleaseFundsResult.v3" -> audit(transfer.id(),
                    TransferEventType.COMPENSATION_STUCK, envelope,
                    Map.of("reason", "S2 rejected or could not confirm release; transfer remains non-terminal"));
            default -> log.warn("Rejected S2 result for unknown step: {}", envelope.getMessageType());
        }
    }

    private String dataStatus(MessageEnvelope envelope) {
        if (envelope.getData() == null) {
            throw new IllegalArgumentException("S2 APPLIED result requires a data payload");
        }
        Map<String, Object> data = objectMapper.convertValue(envelope.getData(),
                new TypeReference<Map<String, Object>>() { });
        Object value = data.get("status");
        return value instanceof String text ? text : null;
    }

    private static String expectedStep(String messageType) {
        return switch (messageType) {
            case "HoldFundsResult.v3" -> "s2-hold";
            case "ExecuteInternalTransferResult.v3" -> "s2-internal-transfer";
            case "CaptureFundsResult.v3" -> "s2-capture";
            case "ReleaseFundsResult.v3" -> "s2-release";
            default -> null;
        };
    }

    private void audit(UUID transferId, TransferEventType type,
                       MessageEnvelope envelope, Object details) {
        try {
            Map<String, Object> payload = new java.util.LinkedHashMap<>();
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
            throw new IllegalStateException("Could not serialize S2 result event", ex);
        }
    }
}
