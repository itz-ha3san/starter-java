package edu.softwarelab.starter.service;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import edu.softwarelab.starter.domain.Transfer;
import edu.softwarelab.starter.domain.TransferEvent;
import edu.softwarelab.starter.domain.TransferEventType;
import edu.softwarelab.starter.domain.TransferRepository;
import edu.softwarelab.starter.domain.TransferStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Transaction boundaries for the REST-backed Saga; network I/O stays outside these transactions. */
@Service
public class S2RestSagaStateService {
    private final TransferRepository transfers;
    private final SagaCommandService commands;
    private final ObjectMapper mapper;

    public S2RestSagaStateService(TransferRepository transfers, SagaCommandService commands,
                                  ObjectMapper mapper) {
        this.transfers = transfers;
        this.commands = commands;
        this.mapper = mapper;
    }

    /**
     * Continues a confirmed Hold exactly once. Internal transfers move to
     * EXECUTING before REST Capture; external transfers atomically enqueue S5
     * and move to CLEARING before the scheduler can observe the next step.
     */
    @Transactional
    public TransferStatus afterHold(UUID transferId) {
        Transfer transfer = transfers.findByIdForUpdate(transferId)
                .orElseThrow(() -> new IllegalStateException("REST Saga transfer not found: " + transferId));
        if (transfer.status() != TransferStatus.FUNDS_RESERVED) {
            return transfer.status();
        }

        if (transfer.isInternal()) {
            if (!transfers.updateStatus(transferId, TransferStatus.EXECUTING, transfer.version())) {
                throw new IllegalStateException("Could not persist REST internal EXECUTING state");
            }
            append(transferId, TransferEventType.TRANSFER_EXECUTION_REQUESTED, Map.of(
                    "transport", "S2_REST",
                    "operation", "CAPTURE",
                    "next_status", TransferStatus.EXECUTING.name()));
            return TransferStatus.EXECUTING;
        }

        UUID commandId = commands.enqueueExternalTransfer(transfer);
        if (!transfers.updateStatus(transferId, TransferStatus.CLEARING, transfer.version())) {
            throw new IllegalStateException("Could not persist CLEARING after enqueueing S5");
        }
        append(transferId, TransferEventType.TRANSFER_EXECUTION_REQUESTED, Map.of(
                "transport", "S2_REST",
                "s5_transport", "KAFKA",
                "command_message_id", commandId,
                "operation_id", commands.operationId("s5-external-transfer", transferId),
                "next_status", TransferStatus.CLEARING.name()));
        return TransferStatus.CLEARING;
    }

    @Transactional
    public boolean markCaptured(UUID transferId, UUID holdId, UUID entryId) {
        Transfer transfer = transfers.findByIdForUpdate(transferId)
                .orElseThrow(() -> new IllegalStateException("REST Capture transfer not found: " + transferId));
        if (transfer.status() == TransferStatus.SETTLED) return true;
        if (transfer.status() != TransferStatus.EXECUTING
                && transfer.status() != TransferStatus.CLEARING) {
            return false;
        }
        if (!transfers.updateStatus(transferId, TransferStatus.SETTLED, transfer.version())) {
            throw new IllegalStateException("Could not persist S2 REST Capture success");
        }
        append(transferId, TransferEventType.FUNDS_CAPTURED, Map.of(
                "transport", "S2_REST", "hold_id", holdId, "capture_entry_id", entryId,
                "next_status", TransferStatus.SETTLED.name()));
        append(transferId, TransferEventType.TRANSFER_SETTLED,
                Map.of("transport", "S2_REST", "final_status", TransferStatus.SETTLED.name()));
        return true;
    }

    /** Only a provider-confirmed no-effect internal Capture may enter compensation. */
    @Transactional
    public boolean beginInternalCompensation(UUID transferId, String reasonCode) {
        Transfer transfer = transfers.findByIdForUpdate(transferId)
                .orElseThrow(() -> new IllegalStateException("REST compensation transfer not found: " + transferId));
        if (!transfer.isInternal()) {
            throw new IllegalArgumentException("Automatic pre-settlement compensation is internal-only");
        }
        if (transfer.status() == TransferStatus.COMPENSATING) return true;
        if (transfer.status() != TransferStatus.EXECUTING
                && transfer.status() != TransferStatus.FUNDS_RESERVED) return false;
        if (!transfers.updateStatus(transferId, TransferStatus.COMPENSATING, transfer.version())) {
            throw new IllegalStateException("Could not persist REST internal compensation state");
        }
        append(transferId, TransferEventType.FUNDS_RELEASE_REQUESTED, Map.of(
                "transport", "S2_REST",
                "reason_code", safeReason(reasonCode),
                "action", "release_confirmed_active_hold",
                "next_status", TransferStatus.COMPENSATING.name()));
        return true;
    }

    @Transactional
    public boolean beginExternalCompensation(UUID transferId, String reason) {
        Transfer transfer = transfers.findByIdForUpdate(transferId)
                .orElseThrow(() -> new IllegalStateException("REST external compensation transfer not found: " + transferId));
        if (transfer.isInternal()) {
            throw new IllegalArgumentException("S5 compensation requires an external transfer");
        }
        if (transfer.status() == TransferStatus.COMPENSATING) return true;
        if (transfer.status() != TransferStatus.CLEARING
                && transfer.status() != TransferStatus.FUNDS_RESERVED) return false;
        if (!transfers.updateStatus(transferId, TransferStatus.COMPENSATING, transfer.version())) {
            throw new IllegalStateException("Could not persist REST external compensation state");
        }
        append(transferId, TransferEventType.FUNDS_RELEASE_REQUESTED, Map.of(
                "transport", "S2_REST",
                "reason", safeReason(reason),
                "authority", "S5_FINAL_DECISION_FAILED",
                "next_status", TransferStatus.COMPENSATING.name()));
        return true;
    }

    @Transactional
    public boolean markReleased(UUID transferId, UUID holdId) {
        Transfer transfer = transfers.findByIdForUpdate(transferId)
                .orElseThrow(() -> new IllegalStateException("REST Release transfer not found: " + transferId));
        if (transfer.status() == TransferStatus.FAILED) return true;
        if (transfer.status() != TransferStatus.COMPENSATING) return false;
        if (!transfers.updateStatus(transferId, TransferStatus.FAILED, transfer.version())) {
            throw new IllegalStateException("Could not persist S2 REST Release success");
        }
        append(transferId, TransferEventType.FUNDS_RELEASED, Map.of(
                "transport", "S2_REST", "hold_id", holdId,
                "next_status", TransferStatus.FAILED.name()));
        append(transferId, TransferEventType.TRANSFER_FAILED,
                Map.of("transport", "S2_REST", "reason", "S2 confirmed Hold RELEASED"));
        return true;
    }

    @Transactional
    public void recordUnknown(UUID transferId, String operation, String reason) {
        Map<String, Object> payload = Map.of(
                "transport", "S2_REST",
                "operation", operation,
                "reason", safeReason(reason),
                "financial_effect_final", false);
        try {
            String serialized = mapper.writeValueAsString(payload);
            var recent = transfers.findEvents(transferId, null, 1);
            if (!recent.isEmpty()) {
                TransferEvent latest = recent.get(0);
                if (latest.eventType() == TransferEventType.S2_RESULT_UNKNOWN
                        && sameUnknownOutcome(latest.payload(), operation, safeReason(reason))) {
                    return;
                }
            }
            transfers.saveEvent(new TransferEvent(UUID.randomUUID(), transferId,
                    TransferEventType.S2_RESULT_UNKNOWN, serialized, OffsetDateTime.now(ZoneOffset.UTC)));
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Could not persist REST Saga event " + TransferEventType.S2_RESULT_UNKNOWN, ex);
        }
    }

    private boolean sameUnknownOutcome(String json, String operation, String reason) {
        if (json == null || json.isBlank()) return false;
        try {
            var node = mapper.readTree(json);
            return operation.equals(node.path("operation").asText(null))
                    && reason.equals(node.path("reason").asText(null));
        } catch (JsonProcessingException ex) {
            return false;
        }
    }

    @Transactional
    public void recordStuck(UUID transferId, String operation, String reason) {
        append(transferId, TransferEventType.COMPENSATION_STUCK, Map.of(
                "transport", "S2_REST",
                "operation", operation,
                "reason", safeReason(reason),
                "automatic_follow_up", false));
    }

    private void append(UUID transferId, TransferEventType type, Object payload) {
        try {
            transfers.saveEvent(new TransferEvent(UUID.randomUUID(), transferId, type,
                    mapper.writeValueAsString(payload), OffsetDateTime.now(ZoneOffset.UTC)));
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Could not persist REST Saga event " + type, ex);
        }
    }

    private static String safeReason(String value) {
        if (value == null || value.isBlank()) return "UNKNOWN";
        return value.length() <= 300 ? value : value.substring(0, 300);
    }
}
