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
 * <p>S2 commands are persisted together with their canonical saga-step payload.
 * S5 commands remain outbox-only because S5 results use their own result flow.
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

    public SagaCommandService(
            OutboxRepository outboxRepository,
            SagaStepRepository sagaSteps,
            ObjectMapper objectMapper) {
        this.outboxRepository = outboxRepository;
        this.sagaSteps = sagaSteps;
        this.objectMapper = objectMapper;
    }

    @Transactional
    public UUID enqueueHoldFunds(Transfer transfer) {
        if (transfer.sourceAccountNumber() == null || !transfer.sourceAccountNumber().matches("^[0-9]+$")) {
            throw new IllegalArgumentException("S2 HoldFunds requires the numeric source account number");
        }

        Map<String, Object> data = Map.of(
                "src_account_id", transfer.sourceAccountNumber(),
                "amount", transfer.amount(),
                "currency", transfer.currency());
        return enqueue(transfer, "s2-hold", S2_HOLD_TOPIC, "HoldFunds.v3", data, null);
    }

    @Transactional
    public UUID enqueueCaptureFunds(Transfer transfer) {
        return enqueue(
                transfer, "s2-capture", S2_CAPTURE_TOPIC,
                "CaptureFunds.v3", Map.of(), null);
    }

    @Transactional
    public UUID enqueueReleaseFunds(Transfer transfer) {
        return enqueue(
                transfer, "s2-release", S2_RELEASE_TOPIC,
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

        return enqueue(
                transfer, "s5-external-transfer",
                S5ExternalTransferProducer.TOPIC,
                S5ExternalTransferProducer.MESSAGE_TYPE,
                data,
                S5ExternalTransferProducer.SCHEMA_VERSION);
    }

    public UUID operationId(String step, UUID transferId) {
        return UUID.nameUUIDFromBytes(
                ("labbank-saga-operation:" + step + ":" + transferId)
                        .getBytes(StandardCharsets.UTF_8));
    }

    private UUID enqueue(
            Transfer transfer,
            String step,
            String topic,
            String messageType,
            Object data,
            String schemaVersion) {

        UUID messageId = messageId(step, transfer.id());
        UUID operationId = operationId(step, transfer.id());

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
            String payload = objectMapper.writeValueAsString(envelope);

            /*
             * S2 result processing resolves the operation through saga_steps
             * and validates the reply against its persisted command_payload.
             *
             * Persist both before enqueueing the message. Since this method is
             * called inside the public @Transactional methods, the step,
             * canonical payload and outbox row share one database transaction.
             */
            if (step.startsWith("s2-")) {
                sagaSteps.ensureStep(transfer.id(), step);

                // Reuse the first canonical payload on retries. In particular,
                // do not let a regenerated occurredAt change the outbox body.
                payload = sagaSteps.persistCommandPayload(
                        transfer.id(), step, payload);
            }

            outboxRepository.enqueue(
                    messageId,
                    transfer.id(),
                    topic,
                    transfer.id().toString(),
                    payload);

            return messageId;
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException(
                    "Could not serialize " + messageType
                            + " command for transfer=" + transfer.id(),
                    ex);
        }
    }

    public UUID messageId(String step, UUID transferId) {
        return UUID.nameUUIDFromBytes(
                ("labbank-saga-message:" + step + ":" + transferId)
                        .getBytes(StandardCharsets.UTF_8));
    }
}
