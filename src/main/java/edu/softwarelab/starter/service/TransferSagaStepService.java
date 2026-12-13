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
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Single-transfer transaction boundary for the RISK_APPROVED -> HOLDING step. */
@Service
public class TransferSagaStepService {
    private static final Logger log = LoggerFactory.getLogger(TransferSagaStepService.class);

    private final TransferRepository transferRepository;
    private final S2CommandPublisher commands;
    private final ObjectMapper objectMapper;
    private final S2HoldReservationService restHoldReservations;
    private final boolean restHoldEnabled;

    @Autowired
    public TransferSagaStepService(TransferRepository transferRepository,
                                   S2CommandPublisher commands,
                                   ObjectMapper objectMapper,
                                   S2HoldReservationService restHoldReservations,
                                   @Value("${s2.rest.hold.enabled:false}") boolean restHoldEnabled) {
        this.transferRepository = transferRepository;
        this.commands = commands;
        this.objectMapper = objectMapper;
        this.restHoldReservations = restHoldReservations;
        this.restHoldEnabled = restHoldEnabled;
    }

    /** Backward-compatible constructor for focused unit tests. */
    public TransferSagaStepService(TransferRepository transferRepository,
                                   S2CommandPublisher commands,
                                   ObjectMapper objectMapper) {
        this(transferRepository, commands, objectMapper, null, false);
    }

    @Transactional
    public boolean startHold(UUID transferId) {
        if (restHoldEnabled) {
            return restHoldReservations.reserve(transferId);
        }

        Transfer transfer = transferRepository.findByIdForUpdate(transferId)
                .orElseThrow(() -> new NoSuchElementException("Transfer not found: " + transferId));
        if (transfer.status() != TransferStatus.RISK_APPROVED) return false;

        UUID commandId = commands.publishHoldFunds(transfer);
        if (!transferRepository.updateStatus(transfer.id(), TransferStatus.HOLDING, transfer.version())) {
            throw new IllegalStateException("Could not atomically start S2 hold for " + transferId);
        }
        appendEvent(transfer.id(), TransferEventType.FUNDS_HOLD_REQUESTED, Map.of(
                "command_message_id", commandId,
                "operation_id", commands.operationId("s2-hold", transfer.id()),
                "topic", S2CommandPublisher.HOLD_TOPIC,
                "correlation_id", transfer.correlationId()));
        log.info("S2 HoldFunds queued transfer={} message_id={} correlation_id={}",
                transfer.id(), commandId, transfer.correlationId());
        return true;
    }

    private void appendEvent(UUID transferId, TransferEventType type, Object payload) {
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
