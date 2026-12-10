package edu.softwarelab.starter.service;

import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import edu.softwarelab.starter.domain.OutboxRepository;
import edu.softwarelab.starter.domain.SagaStepRepository;
import edu.softwarelab.starter.domain.Transfer;
import edu.softwarelab.starter.messaging.MessageEnvelope;
import edu.softwarelab.starter.messaging.S5ExternalTransferProducer;
import edu.softwarelab.starter.messaging.dto.ExecuteExternalTransferData;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Creates immutable, idempotent S2/S5 saga commands in the transactional outbox.
 * Message IDs and operation IDs are deterministic per transfer step, so an
 * outbox replay always carries the same provider idempotency identity and body.
 *
 * <p>Every S2 command also persists its canonical SagaStep and command payload.
 * This is required because S2 result processing resolves and validates replies
 * against the persisted operation and command identities.
 *
 * <p>The S2 wire shape follows asyncapi/asyncS2.yaml v0.4.0 (PROPOSED).
 * S5 uses the current ExecuteExternalTransfer.v3 message from asyncS5.yaml.
 */
@Service
public class SagaCommandService {

    public static final String S2_HOLD_TOPIC = "lab.s3.s2.command.funds.hold.v3";
    public static final String S2_INTERNAL_TOPIC = "lab.s3.s2.command.transfer.internal.v3";
    public static final String S2_CAPTURE_TOPIC = "lab.s3.s2.command.funds.capture.v3";
    public static final String S2_RELEASE_TOPIC = "lab.s3.s2.command.funds.release.v3";

    private final OutboxRepository outboxRepository;
    private final SagaStepRepository sagaSteps;
    private final ObjectMapper objectMapper;

    public SagaCommandService(OutboxRepository outboxRepository,
                              SagaStepRepository sagaSteps,
                              ObjectMapper objectMapper) {
        this.outboxRepository = outboxRepository;
        this.sagaSteps = sagaSteps;
        this.objectMapper = objectMapper;
    }

    @Transactional
    public UUID enqueueHoldFunds(Transfer transfer) {
        if (transfer.sourceAccountNumber() == null
                || !transfer.sourceAccountNumber().matches("^[0-9]+$")) {
            throw new IllegalArgumentException(
                    "S2 HoldFunds requires the numeric source account number");
        }
        Map<String, Object> data = Map.of(
                "src_account_id", transfer.sourceAccountNumber(),
                "amount", transfer.amount(),
                "currency", transfer.currency());
        return enqueue(transfer, "s2-hold", S2_HOLD_TOPIC, "HoldFunds.v3", data, null);
    }

    @Transactional
    public UUID enqueueExecuteInternalTransfer(Transfer transfer) {
        if (!transfer.isInternal() || transfer.destAccountNumber() == null
                || transfer.sourceAccountNumber() == null) {
            throw new IllegalArgumentException(
                    "S2 internal transfer requires both account numbers");
        }
        Map<String, Object> data = Map.of(
                "src_account_id", transfer.sourceAccountNumber(),
                "dest_account_id", transfer.destAccountNumber(),
                "amount", transfer.amount(),
                "currency", transfer.currency());
        return enqueue(transfer, "s2-internal-transfer", S2_INTERNAL_TOPIC,
                "ExecuteInternalTransfer.v3", data, null);
    }

    @Transactional
    public UUID enqueueCaptureFunds(Transfer transfer) {
        return enqueue(transfer, "s2-capture", S2_CAPTURE_TOPIC,
                "CaptureFunds.v3", Map.of(), null);
    }

    @Transactional
    public UUID enqueueReleaseFunds(Transfer transfer) {
        return enqueue(transfer, "s2-release", S2_RELEASE_TOPIC,
                "ReleaseFunds.v3", Map.of(), null);
    }

    @Transactional
    public UUID enqueueExternalTransfer(Transfer transfer) {
        if (transfer.isInternal() || transfer.destIban() == null) {
            throw new IllegalArgumentException(
                    "S5 external transfer requires an external destination IBAN");
        }
        ExecuteExternalTransferData data = new ExecuteExternalTransferData(
                transfer.destIban(), transfer.amount(), transfer.currency());
        return enqueue(transfer, "s5-external-transfer",
                S5ExternalTransferProducer.TOPIC,
                S5ExternalTransferProducer.MESSAGE_TYPE,
                data, S5ExternalTransferProducer.SCHEMA_VERSION);
    }

    public UUID operationId(String step, UUID transferId) {
        return UUID.nameUUIDFromBytes(
                ("labbank-saga-operation:" + step + ":" + transferId)
                        .getBytes(StandardCharsets.UTF_8));
    }

    private UUID enqueue(Transfer transfer, String step, String topic,
                         String messageType, Object data, String schemaVersion) {
        UUID messageId = messageId(step, transfer.id());
        UUID operationId = operationId(step, transfer.id());

        boolean s2Command = step.startsWith("s2-");
        if (s2Command) {
            // The step, immutable command body and outbox row are committed in
            // the same transaction. S2SettlementResultService relies on this row.
            sagaSteps.ensureStep(transfer.id(), step);
        }

        MessageEnvelope envelope = MessageEnvelope.builder()
                .messageId(messageId)
                .schemaVersion(schemaVersion == null ? "3.0" : schemaVersion)
                .transactionId(transfer.id())
                .correlationId(transfer.correlationId())
                .occurredAt(OffsetDateTime.now(ZoneOffset.UTC))
                .producer("S3-PAY")
                .messageType(messageType)
                .operationId(operationId)
                .data(data)
                .build();

        try {
            String proposedPayload = objectMapper.writeValueAsString(envelope);
            String canonicalPayload = s2Command
                    ? sagaSteps.persistCommandPayload(transfer.id(), step, proposedPayload)
                    : proposedPayload;

            outboxRepository.enqueue(messageId, transfer.id(), topic,
                    transfer.id().toString(), canonicalPayload);
            return messageId;
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Could not serialize " + messageType
                    + " command for transfer=" + transfer.id(), ex);
        }
    }

    public UUID messageId(String step, UUID transferId) {
        return UUID.nameUUIDFromBytes(
                ("labbank-saga-message:" + step + ":" + transferId)
                        .getBytes(StandardCharsets.UTF_8));
    }
}
