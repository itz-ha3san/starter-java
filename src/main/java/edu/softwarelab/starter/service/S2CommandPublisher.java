package edu.softwarelab.starter.service;

import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import edu.softwarelab.starter.domain.OutboxRepository;
import edu.softwarelab.starter.domain.S2Transport;
import edu.softwarelab.starter.domain.S2TransportSelectionRepository;
import edu.softwarelab.starter.domain.SagaStepRepository;
import edu.softwarelab.starter.domain.Transfer;
import edu.softwarelab.starter.messaging.MessageEnvelope;
import edu.softwarelab.starter.messaging.dto.S2CommandData;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Builds the six S2 v3 command envelopes and persists them through the
 * transactional outbox. The saga step row is the canonical source of the
 * operation identity and immutable command payload across retries.
 */
@Service
public class S2CommandPublisher {
    public static final String HOLD_TOPIC = "lab.s3.s2.command.funds.hold.v3";
    public static final String INTERNAL_TRANSFER_TOPIC = "lab.s3.s2.command.transfer.internal.v3";
    public static final String CAPTURE_TOPIC = "lab.s3.s2.command.funds.capture.v3";
    public static final String RELEASE_TOPIC = "lab.s3.s2.command.funds.release.v3";
    public static final String REVERSE_TOPIC = "lab.s3.s2.command.transfer.reverse.v3";
    public static final String INQUIRY_TOPIC = "lab.s3.s2.command.operation.inquire.v3";

    private final SagaStepRepository steps;
    private final OutboxRepository outbox;
    private final ObjectMapper mapper;
    private final S2TransportSelectionRepository transportSelections;

    @Autowired
    public S2CommandPublisher(SagaStepRepository steps, OutboxRepository outbox, ObjectMapper mapper,
                              S2TransportSelectionRepository transportSelections) {
        this.steps = steps;
        this.outbox = outbox;
        this.mapper = mapper;
        this.transportSelections = transportSelections;
    }

    /** Backward-compatible constructor for isolated Kafka unit tests. */
    public S2CommandPublisher(SagaStepRepository steps, OutboxRepository outbox, ObjectMapper mapper) {
        this(steps, outbox, mapper, null);
    }

    @Transactional
    public UUID publishHoldFunds(Transfer transfer) {
        requireAccountNumber(transfer.sourceAccountNumber(), "source");
        return publish(transfer, "s2-hold", HOLD_TOPIC, "HoldFunds.v3", new S2CommandData.HoldFunds(
                transfer.sourceAccountNumber(), transfer.amount(), transfer.currency()));
    }

    @Transactional
    public UUID publishExecuteInternalTransfer(Transfer transfer) {
        if (!transfer.isInternal()) throw new IllegalArgumentException("S2 internal transfer requires an internal transfer");
        requireAccountNumber(transfer.sourceAccountNumber(), "source");
        requireAccountNumber(transfer.destAccountNumber(), "destination");
        return publish(transfer, "s2-internal-transfer", INTERNAL_TRANSFER_TOPIC,
                "ExecuteInternalTransfer.v3", new S2CommandData.ExecuteInternalTransfer(
                        transfer.sourceAccountNumber(), transfer.destAccountNumber(),
                        transfer.amount(), transfer.currency()));
    }

    @Transactional
    public UUID publishCaptureFunds(Transfer transfer) {
        return publish(transfer, "s2-capture", CAPTURE_TOPIC, "CaptureFunds.v3", new S2CommandData.Empty());
    }

    @Transactional
    public UUID publishReleaseFunds(Transfer transfer) {
        return publish(transfer, "s2-release", RELEASE_TOPIC, "ReleaseFunds.v3", new S2CommandData.Empty());
    }

    @Transactional
    public UUID publishReverseTransfer(Transfer transfer) {
        return publish(transfer, "s2-reverse", REVERSE_TOPIC, "ReverseTransfer.v3", new S2CommandData.Empty());
    }

    @Transactional
    public UUID publishInquireLedgerOperation(Transfer transfer) {
        return publish(transfer, "s2-inquiry", INQUIRY_TOPIC, "InquireLedgerOperation.v3", new S2CommandData.Empty());
    }

    private UUID publish(Transfer transfer, String step, String topic, String messageType, Object data) {
        if (transportSelections != null
                && transportSelections.findOrDefaultKafka(transfer.id()) != S2Transport.KAFKA) {
            throw new IllegalStateException(
                    "Refusing to enqueue S2 Kafka command for REST-pinned transfer " + transfer.id());
        }
        SagaStepRepository.SagaStep sagaStep = steps.ensureStep(transfer.id(), step);
        UUID messageId = messageId(step, transfer.id());
        MessageEnvelope envelope = MessageEnvelope.builder()
                .messageId(messageId)
                .schemaVersion("3.0")
                .transactionId(transfer.id())
                .correlationId(transfer.correlationId())
                .occurredAt(OffsetDateTime.now(ZoneOffset.UTC))
                .producer("S3-PAY")
                .messageType(messageType)
                .operationId(sagaStep.operationId())
                .data(data)
                .build();
        try {
            String proposedPayload = mapper.writeValueAsString(envelope);
            String canonicalPayload = steps.persistCommandPayload(transfer.id(), step, proposedPayload);
            outbox.enqueue(messageId, transfer.id(), topic, transfer.id().toString(), canonicalPayload);
            return messageId;
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Could not serialize " + messageType
                    + " command for transfer=" + transfer.id(), ex);
        }
    }

    public UUID operationId(String step, UUID transferId) {
        return UUID.nameUUIDFromBytes(("labbank-saga-operation:" + step + ":" + transferId)
                .getBytes(StandardCharsets.UTF_8));
    }

    private static UUID messageId(String step, UUID transferId) {
        return UUID.nameUUIDFromBytes(("labbank-saga-message:" + step + ":" + transferId)
                .getBytes(StandardCharsets.UTF_8));
    }

    private static void requireAccountNumber(String accountNumber, String role) {
        if (accountNumber == null || !accountNumber.matches("^[0-9]{10,12}$")) {
            throw new IllegalArgumentException("S2 " + role + " account number must contain 10 to 12 digits");
        }
    }
}
