package edu.softwarelab.starter.service;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import edu.softwarelab.starter.domain.OutboxRepository;
import edu.softwarelab.starter.domain.S5InquiryRepository;
import edu.softwarelab.starter.domain.Transfer;
import edu.softwarelab.starter.messaging.MessageEnvelope;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class S5InquiryCommandService {

    public static final String TOPIC = "lab.s3.s5.command.transfer.inquire.v3";
    public static final String MESSAGE_TYPE = "InquireExternalTransfer.v3";

    private final S5InquiryRepository inquiries;
    private final OutboxRepository outbox;
    private final ObjectMapper objectMapper;

    public S5InquiryCommandService(S5InquiryRepository inquiries, OutboxRepository outbox, ObjectMapper objectMapper) {
        this.inquiries = inquiries;
        this.outbox = outbox;
        this.objectMapper = objectMapper;
    }

    @Transactional
    public UUID enqueue(Transfer transfer, int attemptNo, OffsetDateTime nextAttemptAt) {
        if (transfer.isInternal())
            throw new IllegalArgumentException("S5 inquiry requires an external transfer");

        UUID messageId = UUID.randomUUID();
        UUID operationId = UUID.randomUUID();

        MessageEnvelope envelope = MessageEnvelope.builder()
                .messageId(messageId)
                .schemaVersion("3.0")
                .transactionId(transfer.id())
                .correlationId(transfer.correlationId())
                .causationId(UUID.nameUUIDFromBytes(("labbank-saga-message:s5-external-transfer:" + transfer.id())
                                .getBytes(java.nio.charset.StandardCharsets.UTF_8)))
                .occurredAt(OffsetDateTime.now(ZoneOffset.UTC))
                .producer("S3-PAY")
                .messageType(MESSAGE_TYPE)
                .operationId(operationId)
                .data(Map.of())
                .build();

        try {
            String payload = objectMapper.writeValueAsString(envelope);
            inquiries.recordAttempt(transfer.id(), operationId, messageId, attemptNo, payload, nextAttemptAt);
            outbox.enqueue(messageId, transfer.id(), TOPIC, transfer.id().toString(), payload);
            return messageId;
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Could not serialize S5 inquiry for transfer " + transfer.id(), ex);
        }
    }
}
