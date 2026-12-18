package edu.softwarelab.starter.service;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import edu.softwarelab.starter.domain.S2TransferReconciliationRepository;
import edu.softwarelab.starter.domain.S2TransferReconciliationRepository.Claim;
import edu.softwarelab.starter.domain.Transfer;
import edu.softwarelab.starter.domain.TransferEvent;
import edu.softwarelab.starter.domain.TransferEventType;
import edu.softwarelab.starter.domain.TransferRepository;
import edu.softwarelab.starter.domain.TransferStatus;
import edu.softwarelab.starter.integration.s2.S2RestOperationsClient.TransferOperationsSnapshot;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Applies only the local state change justified by a read-only S2 snapshot.
 * This class never calls Capture, Release or Reverse.
 */
@Service
public class S2TransferReconciliationStateService {
    private final TransferRepository transfers;
    private final S2TransferReconciliationRepository queue;
    private final ObjectMapper mapper;

    public S2TransferReconciliationStateService(TransferRepository transfers,
                                                S2TransferReconciliationRepository queue,
                                                ObjectMapper mapper) {
        this.transfers = transfers;
        this.queue = queue;
        this.mapper = mapper;
    }

    @Transactional
    public boolean applyReversedSnapshot(Claim claim, TransferOperationsSnapshot snapshot) {
        if (claim == null || snapshot == null
                || !claim.transferId().equals(snapshot.transferId())
                || snapshot.state() != edu.softwarelab.starter.integration.s2.S2RestOperationsClient.TransferLedgerState.REVERSED) {
            throw new IllegalArgumentException("A matching S2 REVERSED snapshot is required");
        }

        Transfer transfer = transfers.findByIdForUpdate(claim.transferId())
                .orElseThrow(() -> new IllegalStateException("S2 reconciliation transfer disappeared"));
        if (transfer.status() == TransferStatus.REVERSED) {
            queue.complete(claim);
            return true;
        }
        if (transfer.status() != TransferStatus.SETTLED) {
            return false;
        }
        if (!transfers.markReversedFromS2Inquiry(transfer.id(), transfer.version())) {
            return false;
        }

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("source", "S2_TRANSFER_OPERATIONS_INQUIRY");
        payload.put("provider_state", snapshot.state().name());
        payload.put("s3_observed_at", OffsetDateTime.now(ZoneOffset.UTC).toString());
        if (snapshot.observedAt() != null && !snapshot.observedAt().isBlank()) {
            payload.put("provider_observed_at", snapshot.observedAt());
        }
        try {
            transfers.saveEvent(new TransferEvent(UUID.randomUUID(), transfer.id(),
                    TransferEventType.TRANSFER_REVERSED,
                    mapper.writeValueAsString(payload), OffsetDateTime.now(ZoneOffset.UTC)));
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Could not serialize S2 reversal audit event", ex);
        }
        queue.complete(claim);
        return true;
    }

    @Transactional
    public void completeNoLongerSettled(Claim claim) {
        queue.complete(claim);
    }
}
