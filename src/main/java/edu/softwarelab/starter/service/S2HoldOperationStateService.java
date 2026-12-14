package edu.softwarelab.starter.service;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import edu.softwarelab.starter.domain.S2HoldOperationRepository;
import edu.softwarelab.starter.domain.S2HoldOperationRepository.HoldOperation;
import edu.softwarelab.starter.domain.Transfer;
import edu.softwarelab.starter.domain.TransferEvent;
import edu.softwarelab.starter.domain.TransferEventType;
import edu.softwarelab.starter.domain.TransferRepository;
import edu.softwarelab.starter.domain.TransferStatus;
import edu.softwarelab.starter.domain.S2TransferTransportRepository;
import edu.softwarelab.starter.domain.S2TransferTransportRepository.Transport;
import org.springframework.beans.factory.annotation.Autowired;
import edu.softwarelab.starter.integration.s2.S2RestHoldClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Transactional state changes around the non-transactional S2 HTTP request. */
@Service
public class S2HoldOperationStateService {
    private final TransferRepository transfers;
    private final S2HoldOperationRepository operations;
    private final S2RestHoldClient client;
    private final ObjectMapper objectMapper;
    private final S2TransferTransportRepository transports;

    @Autowired
    public S2HoldOperationStateService(TransferRepository transfers,
                                       S2HoldOperationRepository operations,
                                       S2RestHoldClient client,
                                       ObjectMapper objectMapper,
                                       S2TransferTransportRepository transports) {
        this.transfers = transfers;
        this.operations = operations;
        this.client = client;
        this.objectMapper = objectMapper;
        this.transports = transports;
    }

    /** Backward-compatible constructor for focused tests without transport storage. */
    public S2HoldOperationStateService(TransferRepository transfers,
                                       S2HoldOperationRepository operations,
                                       S2RestHoldClient client,
                                       ObjectMapper objectMapper) {
        this.transfers = transfers;
        this.operations = operations;
        this.client = client;
        this.objectMapper = objectMapper;
        this.transports = null;
    }

    /** Commits HOLDING and the immutable request before any network call. */
    @Transactional
    public Optional<PreparedHold> prepare(UUID transferId) {
        Transfer transfer = transfers.findByIdForUpdate(transferId).orElse(null);
        if (transfer == null) return Optional.empty();
        if (transports != null
                && transports.findOrDefaultKafka(transferId) != Transport.REST) {
            return Optional.empty();
        }

        if (transfer.status() == TransferStatus.FUNDS_RESERVED) {
            return operations.findByTransferId(transferId)
                    .filter(op -> "APPLIED".equals(op.status()))
                    .map(op -> new PreparedHold(transfer, null, op, true));
        }

        if (transfer.status() == TransferStatus.RISK_APPROVED) {
            if (transfer.sourceAccountId() == null) {
                throw new IllegalArgumentException("S2 REST Hold requires the resolved source account UUID");
            }
            S2RestHoldClient.HoldCommand command = client.prepareHold(
                    transfer.sourceAccountId(), transfer.amount(), transfer.currency(), transfer.id());
            HoldOperation operation = operations.prepare(
                    transfer.id(), command.idempotencyKey(), command.requestBody());
            if (!transfers.updateStatus(transfer.id(), TransferStatus.HOLDING, transfer.version())) {
                throw new IllegalStateException("Could not persist HOLDING before S2 REST request");
            }
            appendEvent(transfer.id(), TransferEventType.FUNDS_HOLD_REQUESTED, Map.of(
                    "idempotency_key", command.idempotencyKey(),
                    "request_body", command.requestBody(),
                    "transport", "S2_REST",
                    "correlation_id", transfer.correlationId()));
            return Optional.of(new PreparedHold(transfer, command, operation, false));
        }

        if (transfer.status() != TransferStatus.HOLDING) return Optional.empty();
        HoldOperation operation = operations.findByTransferId(transferId).orElse(null);
        if (operation == null) return Optional.empty(); // Do not mix with an existing Kafka Hold.
        if (transfer.sourceAccountId() == null) {
            throw new IllegalStateException("Persisted S2 Hold has no source account identity");
        }
        S2RestHoldClient.HoldCommand command = new S2RestHoldClient.HoldCommand(
                operation.idempotencyKey(), operation.requestBody(), transfer.amount(),
                transfer.sourceAccountId(), transfer.id());
        return Optional.of(new PreparedHold(transfer, command, operation, false));
    }

    @Transactional
    public HoldOperation applied(UUID transferId, UUID holdId, String responseBody) {
        Transfer transfer = transfers.findByIdForUpdate(transferId)
                .orElseThrow(() -> new IllegalStateException("Transfer disappeared during S2 Hold"));
        HoldOperation operation = operations.markApplied(transferId, holdId, responseBody);
        if (transfer.status() == TransferStatus.HOLDING) {
            if (!transfers.updateStatus(transferId, TransferStatus.FUNDS_RESERVED, transfer.version())) {
                throw new IllegalStateException("Could not persist confirmed S2 Hold");
            }
            appendEvent(transferId, TransferEventType.FUNDS_HELD, Map.of(
                    "hold_id", holdId,
                    "status", "ACTIVE",
                    "transport", "S2_REST",
                    "next_status", TransferStatus.FUNDS_RESERVED.name()));
        } else if (transfer.status() != TransferStatus.FUNDS_RESERVED) {
            throw new IllegalStateException("S2 Hold result arrived in unexpected transfer state "
                    + transfer.status());
        }
        return operation;
    }

    @Transactional
    public HoldOperation rejected(UUID transferId) {
        Transfer transfer = transfers.findByIdForUpdate(transferId)
                .orElseThrow(() -> new IllegalStateException("Transfer disappeared during S2 Hold rejection"));
        HoldOperation operation = operations.markRejected(transferId, "INSUFFICIENT_FUNDS");
        if ("APPLIED".equals(operation.status())) return operation;
        if (transfer.status() == TransferStatus.HOLDING) {
            if (!transfers.updateStatus(transferId, TransferStatus.HOLD_FAILED, transfer.version())) {
                throw new IllegalStateException("Could not persist definitive S2 Hold rejection");
            }
            appendEvent(transferId, TransferEventType.TRANSFER_FAILED, Map.of(
                    "reason_code", "INSUFFICIENT_FUNDS",
                    "transport", "S2_REST",
                    "next_status", TransferStatus.HOLD_FAILED.name()));
        } else if (transfer.status() != TransferStatus.HOLD_FAILED) {
            throw new IllegalStateException("S2 Hold rejection arrived in unexpected transfer state "
                    + transfer.status());
        }
        return operation;
    }

    @Transactional
    public HoldOperation unknown(UUID transferId, String errorCode) {
        HoldOperation operation = operations.markUnknown(transferId, errorCode);
        appendEvent(transferId, TransferEventType.S2_RESULT_UNKNOWN, Map.of(
                "reason_code", errorCode,
                "transport", "S2_REST",
                "operation_status", operation.status(),
                "financial_effect_final", "APPLIED".equals(operation.status())
                        || "REJECTED".equals(operation.status())));
        return operation;
    }

    private void appendEvent(UUID transferId, TransferEventType type, Object payload) {
        try {
            transfers.saveEvent(new TransferEvent(UUID.randomUUID(), transferId, type,
                    objectMapper.writeValueAsString(payload), OffsetDateTime.now(ZoneOffset.UTC)));
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Could not serialize S2 Hold event " + type, ex);
        }
    }

    public record PreparedHold(
            Transfer transfer,
            S2RestHoldClient.HoldCommand command,
            HoldOperation operation,
            boolean alreadyApplied) { }
}
