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
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Durable S3 Saga driver. Once S4 (including a manual-review callback) records
 * RISK_APPROVED, this service atomically persists the S2 HoldFunds command and
 * moves the aggregate to HOLDING. It does not interpret a Kafka broker ACK as
 * a ledger hold; only the typed S2 HoldFundsResult can move it to FUNDS_RESERVED.
 */
@Service
public class TransferSagaService {
    private static final Logger log = LoggerFactory.getLogger(TransferSagaService.class);

    private final TransferRepository transferRepository;
    private final SagaCommandService commands;
    private final ObjectMapper objectMapper;

    public TransferSagaService(
            TransferRepository transferRepository,
            SagaCommandService commands,
            ObjectMapper objectMapper) {
        this.transferRepository = transferRepository;
        this.commands = commands;
        this.objectMapper = objectMapper;
    }

    @Scheduled(fixedDelayString = "${s3.saga.poll-interval-ms:500}")
    public void advanceApprovedTransfers() {
        for (Transfer candidate : transferRepository.findByStatus(TransferStatus.RISK_APPROVED, 50)) {
            try {
                startHold(candidate.id());
            } catch (RuntimeException ex) {
                log.error("Could not start S2 hold saga transfer={} correlation_id={}",
                        candidate.id(), candidate.correlationId(), ex);
            }
        }
    }

    @Transactional
    public boolean startHold(UUID transferId) {
        Transfer transfer = transferRepository.findByIdForUpdate(transferId)
                .orElseThrow(() -> new NoSuchElementException("Transfer not found: " + transferId));
        if (transfer.status() != TransferStatus.RISK_APPROVED) return false;

        UUID commandId = commands.enqueueHoldFunds(transfer);
        if (!transferRepository.updateStatus(transfer.id(), TransferStatus.HOLDING, transfer.version())) {
            throw new IllegalStateException("Could not atomically start S2 hold for " + transferId);
        }
        appendEvent(transfer.id(), TransferEventType.FUNDS_HOLD_REQUESTED, Map.of(
                "command_message_id", commandId,
                "operation_id", commands.operationId("s2-hold", transfer.id()),
                "topic", SagaCommandService.S2_HOLD_TOPIC,
                "correlation_id", transfer.correlationId()));
        log.info("S2 HoldFunds queued transfer={} message_id={} correlation_id={}",
                transfer.id(), commandId, transfer.correlationId());
        return true;
    }

    void appendEvent(UUID transferId, TransferEventType type, Object payload) {
        try {
            transferRepository.saveEvent(new TransferEvent(
                    UUID.randomUUID(), transferId, type,
                    objectMapper.writeValueAsString(payload),
                    OffsetDateTime.now(ZoneOffset.UTC)));
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Could not serialize saga event " + type, ex);
        }
    }
}
