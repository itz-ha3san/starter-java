package edu.softwarelab.starter.service;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.UUID;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import edu.softwarelab.starter.domain.Transfer;
import edu.softwarelab.starter.domain.TransferEvent;
import edu.softwarelab.starter.domain.TransferEventType;
import edu.softwarelab.starter.domain.TransferRepository;
import edu.softwarelab.starter.domain.TransferStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Transactional Kafka implementation of RISK_APPROVED -> HOLDING. */
@Service
public class TransferSagaStepKafkaService {
    private static final Logger log = LoggerFactory.getLogger(TransferSagaStepKafkaService.class);
    private final TransferRepository transfers;
    private final S2CommandPublisher commands;
    private final ObjectMapper mapper;

    public TransferSagaStepKafkaService(TransferRepository transfers, S2CommandPublisher commands,
                                        ObjectMapper mapper) {
        this.transfers = transfers;
        this.commands = commands;
        this.mapper = mapper;
    }

    @Transactional
    public boolean startHold(UUID transferId) {
        Transfer transfer = transfers.findByIdForUpdate(transferId)
                .orElseThrow(() -> new NoSuchElementException("Transfer not found: " + transferId));
        if (transfer.status() != TransferStatus.RISK_APPROVED) return false;

        UUID commandId = commands.publishHoldFunds(transfer);
        if (!transfers.updateStatus(transfer.id(), TransferStatus.HOLDING, transfer.version())) {
            throw new IllegalStateException("Could not atomically start S2 Kafka Hold for " + transferId);
        }
        append(transfer.id(), TransferEventType.FUNDS_HOLD_REQUESTED, Map.of(
                "command_message_id", commandId,
                "operation_id", commands.operationId("s2-hold", transfer.id()),
                "transport", "KAFKA",
                "topic", S2CommandPublisher.HOLD_TOPIC,
                "correlation_id", transfer.correlationId()));
        log.info("S2 Kafka Hold queued transfer={} message_id={} correlation_id={}",
                transfer.id(), commandId, transfer.correlationId());
        return true;
    }

    private void append(UUID transferId, TransferEventType type, Object payload) {
        try {
            transfers.saveEvent(new TransferEvent(UUID.randomUUID(), transferId, type,
                    mapper.writeValueAsString(payload), OffsetDateTime.now(ZoneOffset.UTC)));
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Could not serialize Kafka Saga event " + type, ex);
        }
    }
}
