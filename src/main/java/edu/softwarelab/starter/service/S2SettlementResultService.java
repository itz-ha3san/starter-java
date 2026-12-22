package edu.softwarelab.starter.service;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.UUID;
import java.util.Objects;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import edu.softwarelab.starter.domain.Transfer;
import edu.softwarelab.starter.domain.TransferEvent;
import edu.softwarelab.starter.domain.TransferEventType;
import edu.softwarelab.starter.domain.TransferRepository;
import edu.softwarelab.starter.domain.SagaStepRepository;
import edu.softwarelab.starter.domain.S2Transport;
import edu.softwarelab.starter.domain.S2TransportSelectionRepository;
import edu.softwarelab.starter.domain.SagaStepRepository.SagaStep;
import edu.softwarelab.starter.domain.TransferStatus;
import edu.softwarelab.starter.messaging.MessageEnvelope;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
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
    private final SagaStepRepository steps;
    private final SagaCommandService commands;
    private final S2CommandPublisher s2Commands;
    private final ObjectMapper objectMapper;
    private final S2TransportSelectionRepository transportSelections;

    @Autowired
    public S2SettlementResultService(TransferRepository transfers,
                            SagaStepRepository steps,
                            SagaCommandService commands,
                            S2CommandPublisher s2Commands,
                            ObjectMapper objectMapper,
                            S2TransportSelectionRepository transportSelections) {
        this.transfers = transfers;
        this.steps = steps;
        this.commands = commands;
        this.s2Commands = s2Commands;
        this.objectMapper = objectMapper;
        this.transportSelections = transportSelections;
    }

    public S2SettlementResultService(TransferRepository transfers,
                            SagaStepRepository steps,
                            SagaCommandService commands,
                            S2CommandPublisher s2Commands,
                            ObjectMapper objectMapper) {
        this(transfers, steps, commands, s2Commands, objectMapper, null);
    }

    @Transactional
    public void apply(MessageEnvelope envelope) {
        if (envelope == null || envelope.getMessageId() == null
                || envelope.getTransactionId() == null || envelope.getOperationId() == null
                || envelope.getMessageType() == null || envelope.getOutcome() == null
                || envelope.getCorrelationId() == null || envelope.getCausationId() == null
                || envelope.getOccurredAt() == null) {
            log.warn("Ignoring incomplete S2 result envelope");
            return;
        }
        if (!"3.0".equals(envelope.getSchemaVersion()) || !"S2-LDG".equals(envelope.getProducer())) {
            log.warn("Ignoring S2 result with unexpected producer/schema_version message_id={}",
                    envelope.getMessageId());
            return;
        }

        if (transportSelections != null
                && transportSelections.findOrDefaultKafka(envelope.getTransactionId()) == S2Transport.REST) {
            log.warn("Ignoring late Kafka S2 result for REST-pinned transfer={} message_id={}",
                    envelope.getTransactionId(), envelope.getMessageId());
            return;
        }

        String expectedStep = expectedStep(envelope.getMessageType());
        if (expectedStep == null) {
            log.warn("Ignoring unsupported S2 result message_type={} message_id={}",
                    envelope.getMessageType(), envelope.getMessageId());
            return;
        }

        SagaStep sagaStep = steps.findByOperationId(envelope.getOperationId()).orElse(null);
        if (sagaStep == null) {
            log.warn("Ignoring S2 result for unknown operation_id={} message_id={}",
                    envelope.getOperationId(), envelope.getMessageId());
            return;
        }
        UUID transferId = sagaStep.transferId();
        if (!transferId.equals(envelope.getTransactionId())
                || !expectedStep.equals(sagaStep.step())) {
            log.warn("Ignoring mismatched S2 result operation_id={} transaction_id={} step={} message_type={}",
                    envelope.getOperationId(), envelope.getTransactionId(), sagaStep.step(),
                    envelope.getMessageType());
            return;
        }
        if (!validateCausation(envelope, sagaStep)) {
            log.warn("Ignoring S2 result with mismatched causation or command identity message_id={}",
                    envelope.getMessageId());
            return;
        }

        String outcome = envelope.getOutcome();
        boolean hasData = envelope.getData() != null;
        boolean hasError = envelope.getError() != null;
        if ("APPLIED".equals(outcome) && (!hasData || hasError)) {
            log.warn("Ignoring malformed APPLIED S2 result message_id={}", envelope.getMessageId());
            return;
        }
        if (("REJECTED".equals(outcome) || "UNKNOWN".equals(outcome)) && (!hasError || hasData)) {
            log.warn("Ignoring malformed {} S2 result message_id={}", outcome, envelope.getMessageId());
            return;
        }
        if ("PENDING".equals(outcome) && (hasData || hasError)) {
            log.warn("Ignoring malformed PENDING S2 result message_id={}", envelope.getMessageId());
            return;
        }
        if (!java.util.Set.of("APPLIED", "REJECTED", "UNKNOWN", "PENDING").contains(outcome)) {
            log.warn("Ignoring unsupported S2 result outcome={} message_id={}", outcome, envelope.getMessageId());
            return;
        }

        Transfer transfer = transfers.findByIdForUpdate(transferId).orElse(null);
        if (transfer == null) {
            log.warn("Ignoring S2 result for unknown transfer={} message_id={}",
                    transferId, envelope.getMessageId());
            return;
        }
        if (!Objects.equals(transfer.correlationId(), envelope.getCorrelationId())) {
            log.warn("Ignoring S2 result with mismatched correlation_id transfer={} message_id={}",
                    transferId, envelope.getMessageId());
            return;
        }
        String appliedDataStatus = null;
        if ("APPLIED".equals(outcome)) {
            String requiredStatus = expectedDataStatus(envelope.getMessageType());
            if (requiredStatus != null) {
                appliedDataStatus = dataStatus(envelope);
                if (!requiredStatus.equals(appliedDataStatus)) {
                    log.warn("Ignoring S2 APPLIED result with unexpected data status type={} message_id={}",
                            envelope.getMessageType(), envelope.getMessageId());
                    return;
                }
            }
        }
        String resultJson;
        try {
            resultJson = objectMapper.writeValueAsString(envelope);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Could not serialize S2 result", ex);
        }
        TransferRepository.S2ResultInboxRegistration inboxResult =
                transfers.registerS2ResultMessage(envelope.getMessageId(), envelope.getOperationId(),
                        transferId, sha256(resultJson));
        if (inboxResult == TransferRepository.S2ResultInboxRegistration.DUPLICATE) {
            log.info("Duplicate S2 result ignored transfer={} message_id={}",
                    transferId, envelope.getMessageId());
            return;
        }
        if (inboxResult == TransferRepository.S2ResultInboxRegistration.CONFLICT) {
            log.warn("Ignoring S2 message_id reuse with a different operation or payload message_id={}",
                    envelope.getMessageId());
            return;
        }

        boolean invalidOperationError = ("REJECTED".equals(outcome) || "UNKNOWN".equals(outcome))
                && !isValidOperationError(envelope);
        String persistedOutcome = invalidOperationError ? "UNKNOWN" : outcome;
        if (!steps.recordResult(transferId, expectedStep, persistedOutcome, resultJson)) {
            audit(transferId, TransferEventType.S2_RESULT_UNKNOWN, envelope,
                    Map.of("reason", "late result ignored because saga step is already terminal"));
            return;
        }

        if (invalidOperationError) {
            // A malformed REJECTED must never start compensation or mark a
            // transfer failed. Preserve it as UNKNOWN and wait for a valid
            // provider result/inquiry under the same logical operation.
            audit(transferId, TransferEventType.S2_RESULT_UNKNOWN, envelope,
                    Map.of("reason", "invalid OperationError schema, code or correlation binding; rejection was not trusted"));
            log.warn("S2 {} result has an invalid OperationError; retained as UNKNOWN transfer={} message_id={}",
                    outcome, transferId, envelope.getMessageId());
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

        if ("ReverseTransferResult.v3".equals(envelope.getMessageType())
                || "InquireLedgerOperationResult.v3".equals(envelope.getMessageType())) {
            audit(transferId, TransferEventType.S2_RESULT_UNKNOWN, envelope,
                    Map.of("reason", "result recorded; no transfer-state transition is defined for this operation"));
            return;
        }
        String status = appliedDataStatus != null ? appliedDataStatus : dataStatus(envelope);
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
            Transfer reserved = transfers.findByIdForUpdate(transfer.id())
                    .orElseThrow(() -> new IllegalStateException(
                            "Transfer disappeared after S2 HELD confirmation: " + transfer.id()));
            if (!transfers.updateStatus(reserved.id(), TransferStatus.EXECUTING, reserved.version())) {
                throw new IllegalStateException("Could not persist EXECUTING after queuing the S2 internal transfer");
            }
            audit(transfer.id(), TransferEventType.TRANSFER_EXECUTION_REQUESTED, envelope,
                    Map.of("command_message_id", commandId, "operation_id",
                            commands.operationId("s2-internal-transfer", transfer.id()),
                            "next_status", TransferStatus.EXECUTING.name()));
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
        if (transfer.status() != TransferStatus.EXECUTING
                && transfer.status() != TransferStatus.FUNDS_RESERVED) {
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
                    if (!transfers.updateStatus(transfer.id(), TransferStatus.HOLD_FAILED, transfer.version())) {
                        throw new IllegalStateException("Could not persist rejected S2 hold");
                    }
                    audit(transfer.id(), TransferEventType.TRANSFER_FAILED, envelope,
                            Map.of("reason", "S2 definitively rejected HoldFunds; no funds were reserved",
                                    "next_status", TransferStatus.HOLD_FAILED.name()));
                }
            }
            case "ExecuteInternalTransferResult.v3" -> {
                if (transfer.status() == TransferStatus.FUNDS_RESERVED
                        || transfer.status() == TransferStatus.EXECUTING) {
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

    /**
     * Enforces the S2 v3 OperationError contract before a REJECTED/UNKNOWN
     * result can influence saga state. A rejected result is definitive only
     * when its complete machine-readable problem identity is consistent.
     */
    private boolean isValidOperationError(MessageEnvelope envelope) {
        Map<String, Object> error = envelope.getError();
        if (error == null || !error.keySet().equals(java.util.Set.of(
                "code", "retryable", "public_message", "problem"))) {
            return false;
        }
        Object rawCode = error.get("code");
        Object retryable = error.get("retryable");
        Object rawPublicMessage = error.get("public_message");
        Object rawProblem = error.get("problem");
        if (!(rawCode instanceof String code) || code.isBlank()
                || !(retryable instanceof Boolean)
                || !(rawPublicMessage instanceof String publicMessage) || publicMessage.isBlank()
                || !(rawProblem instanceof Map<?, ?> problem)) {
            return false;
        }

        Object rawType = problem.get("type");
        Object rawTitle = problem.get("title");
        Object rawStatus = problem.get("status");
        Object rawProblemCode = problem.get("code");
        Object rawDetail = problem.get("detail");
        Object rawCorrelationId = problem.get("correlation_id");
        if (!(rawType instanceof String type) || type.isBlank()
                || !(rawTitle instanceof String)
                || !(rawStatus instanceof Number status)
                || !(rawProblemCode instanceof String problemCode) || problemCode.isBlank()
                || !(rawDetail instanceof String)
                || !(rawCorrelationId instanceof String problemCorrelationId)) {
            return false;
        }
        try {
            if (!java.net.URI.create(type).isAbsolute()) return false;
        } catch (IllegalArgumentException ex) {
            return false;
        }
        double statusValue = status.doubleValue();
        return statusValue == Math.rint(statusValue)
                && statusValue >= 400 && statusValue <= 599
                && code.equals(problemCode)
                && envelope.getCorrelationId().toString().equals(problemCorrelationId);
    }

    private String dataStatus(MessageEnvelope envelope) {
        if (envelope.getData() == null) {
            throw new IllegalArgumentException("S2 APPLIED result requires a data payload");
        }
        Map<String, Object> data = objectMapper.convertValue(envelope.getData(),
                new TypeReference<Map<String, Object>>() { });
        if (data == null || data.size() != 1 || !data.containsKey("status")
                || !(data.get("status") instanceof String status) || status.isBlank()) {
            throw new IllegalArgumentException(
                    "S2 result data must match the closed schema containing only a non-blank status field");
        }
        return status;
    }

    private static String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 is unavailable", ex);
        }
    }

    private boolean validateCausation(MessageEnvelope envelope, SagaStep sagaStep) {
        if (sagaStep.commandPayload() == null) {
            return false;
        }
        try {
            var command = objectMapper.readTree(sagaStep.commandPayload());
            String commandType = command.path("message_type").asText();
            String commandId = command.path("message_id").asText();
            String commandTransferId = command.path("transaction_id").asText();
            String commandOperationId = command.path("operation_id").asText();
            if (!commandType.equals(expectedCommandType(envelope.getMessageType()))
                    || !commandId.equals(envelope.getCausationId().toString())
                    || !commandTransferId.equals(sagaStep.transferId().toString())
                    || !commandOperationId.equals(sagaStep.operationId().toString())) {
                return false;
            }
            return true;
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Could not read persisted S2 command payload", ex);
        }
    }

    private static String expectedDataStatus(String messageType) {
        return switch (messageType) {
            case "HoldFundsResult.v3" -> "HELD";
            case "ExecuteInternalTransferResult.v3" -> "INTERNAL_TRANSFERRED";
            case "CaptureFundsResult.v3" -> "CAPTURED";
            case "ReleaseFundsResult.v3" -> "RELEASED";
            default -> null;
        };
    }

    private static String expectedCommandType(String resultType) {
        return switch (resultType) {
            case "HoldFundsResult.v3" -> "HoldFunds.v3";
            case "ExecuteInternalTransferResult.v3" -> "ExecuteInternalTransfer.v3";
            case "CaptureFundsResult.v3" -> "CaptureFunds.v3";
            case "ReleaseFundsResult.v3" -> "ReleaseFunds.v3";
            case "ReverseTransferResult.v3" -> "ReverseTransfer.v3";
            case "InquireLedgerOperationResult.v3" -> "InquireLedgerOperation.v3";
            default -> "";
        };
    }

    private static String expectedStep(String messageType) {
        return switch (messageType) {
            case "HoldFundsResult.v3" -> "s2-hold";
            case "ExecuteInternalTransferResult.v3" -> "s2-internal-transfer";
            case "CaptureFundsResult.v3" -> "s2-capture";
            case "ReleaseFundsResult.v3" -> "s2-release";
            case "ReverseTransferResult.v3" -> "s2-reverse";
            case "InquireLedgerOperationResult.v3" -> "s2-inquiry";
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
