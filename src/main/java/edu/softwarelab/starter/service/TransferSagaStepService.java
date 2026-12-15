package edu.softwarelab.starter.service;

import java.util.NoSuchElementException;
import java.util.UUID;

import edu.softwarelab.starter.domain.S2Transport;
import edu.softwarelab.starter.domain.S2TransportSelectionRepository;
import edu.softwarelab.starter.domain.Transfer;
import edu.softwarelab.starter.domain.TransferRepository;
import edu.softwarelab.starter.domain.TransferStatus;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * Pins one transport for the entire transfer Saga, then delegates to a
 * transactional Kafka starter or the REST coordinator. Selection commits
 * before either transport performs a financial operation.
 */
@Service
public class TransferSagaStepService {
    private final TransferRepository transfers;
    private final S2TransportSelectionRepository selections;
    private final TransferSagaStepKafkaService kafka;
    private final S2RestSagaCoordinator rest;
    private final S2Transport configuredTransport;

    @Autowired
    public TransferSagaStepService(TransferRepository transfers,
                                   S2TransportSelectionRepository selections,
                                   TransferSagaStepKafkaService kafka,
                                   S2RestSagaCoordinator rest,
                                   @Value("${s2.transport:KAFKA}") String configuredTransport) {
        this.transfers = transfers;
        this.selections = selections;
        this.kafka = kafka;
        this.rest = rest;
        this.configuredTransport = S2Transport.parse(configuredTransport);
    }

    /** Backward-compatible constructor for Kafka-only focused unit tests. */
    public TransferSagaStepService(TransferRepository transfers,
                                   S2CommandPublisher commands,
                                   com.fasterxml.jackson.databind.ObjectMapper mapper) {
        this(transfers, null, new TransferSagaStepKafkaService(transfers, commands, mapper), null, "KAFKA");
    }

    /** Legacy Hold-only toggle constructor remains fail-closed. */
    public TransferSagaStepService(TransferRepository transfers,
                                   S2CommandPublisher commands,
                                   com.fasterxml.jackson.databind.ObjectMapper mapper,
                                   boolean legacyRestHoldEnabled) {
        this(transfers, commands, mapper);
        if (legacyRestHoldEnabled) {
            throw new IllegalStateException(
                    "S2_REST_HOLD_ENABLED is removed; select the complete Saga transport using S2_TRANSPORT");
        }
    }

    public boolean startHold(UUID transferId) {
        if (transferId == null) throw new IllegalArgumentException("Transfer ID is required");
        // Compatibility constructor is intentionally Kafka-only and bypasses selection lookups.
        if (selections == null) return kafka.startHold(transferId);
        Transfer transfer = transfers.findById(transferId)
                .orElseThrow(() -> new NoSuchElementException("Transfer not found: " + transferId));

        // A pinned REST transfer may be resumed from HOLDING/FUNDS_RESERVED after a crash.
        if (transfer.status() != TransferStatus.RISK_APPROVED) {
            if (selections != null
                    && selections.findOrDefaultKafka(transferId) == S2Transport.REST) {
                return rest.startHold(transferId);
            }
            return false;
        }

        if (selections == null) return kafka.startHold(transferId);
        S2Transport selected = selections.selectOrGet(transferId, configuredTransport);
        return selected == S2Transport.REST
                ? rest.startHold(transferId)
                : kafka.startHold(transferId);
    }
}
