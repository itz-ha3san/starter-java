package edu.softwarelab.starter.service;

import java.util.Optional;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import edu.softwarelab.starter.domain.S2HoldOperationRepository.HoldOperation;
import edu.softwarelab.starter.integration.s2.S2RestHoldClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Coordinates durable S2 Hold state with an HTTP call made outside database
 * transactions. The same persisted key/body is reused after every ambiguity.
 */
@Service
public class S2HoldReservationService {
    private final S2RestHoldClient client;
    private final S2HoldOperationStateService state;
    private static final Logger log = LoggerFactory.getLogger(S2HoldReservationService.class);

    private final ObjectMapper objectMapper;
    private final edu.softwarelab.starter.domain.S2HoldOperationRepository operations;
    private final boolean enabled;

    @Autowired
    public S2HoldReservationService(S2RestHoldClient client,
                                    S2HoldOperationStateService state,
                                    ObjectMapper objectMapper,
                                    edu.softwarelab.starter.domain.S2HoldOperationRepository operations,
                                    @Value("${s2.rest.hold.enabled:false}") boolean enabled) {
        if (enabled) {
            throw new IllegalStateException(
                    "S2 REST Hold-only recovery is disabled because subsequent Saga operations still use Kafka; "
                    + "enable REST only after the full-Saga transport implementation in KAN-110.");
        }
        this.client = client;
        this.state = state;
        this.objectMapper = objectMapper;
        this.operations = operations;
        this.enabled = false;
    }

    /** Backward-compatible constructor for focused unit tests. */
    public S2HoldReservationService(S2RestHoldClient client,
                                    S2HoldOperationStateService state,
                                    ObjectMapper objectMapper) {
        this(client, state, objectMapper, null, false);
    }

    /** Recovers operations left PENDING/UNKNOWN by a process crash or timeout. */
    @Scheduled(fixedDelayString = "${s2.rest.recovery-poll-interval-ms:5000}")
    public void recoverPending() {
        if (!enabled || operations == null) return;
        var ids = operations.findRecoverableTransferIds(
                OffsetDateTime.now(ZoneOffset.UTC).minusSeconds(10), 50);
        for (UUID transferId : ids) {
            try {
                reserve(transferId);
            } catch (RuntimeException ex) {
                log.warn("S2 REST Hold recovery remains unresolved transfer={}", transferId, ex);
            }
        }
    }

    /**
     * Starts or recovers the Hold operation. Returns false when the transfer is
     * not in a state eligible for this REST Hold path.
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public boolean reserve(java.util.UUID transferId) {
        Optional<S2HoldOperationStateService.PreparedHold> preparedResult = state.prepare(transferId);
        if (preparedResult.isEmpty()) return false;

        S2HoldOperationStateService.PreparedHold prepared = preparedResult.get();
        HoldOperation operation = prepared.operation();
        if (prepared.alreadyApplied()) return true;

        if ("APPLIED".equals(operation.status())) {
            state.applied(transferId, operation.holdId(), operation.responseBody());
            return true;
        }
        if ("REJECTED".equals(operation.status())) {
            HoldOperation latest = state.rejected(transferId);
            if (latest != null && "APPLIED".equals(latest.status())) return true;
            throw new S2RestHoldClient.S2HoldRejectedException(422, null);
        }

        try {
            S2RestHoldClient.HoldResponse response =
                    client.createHold(prepared.command(), prepared.transfer().correlationId());
            String responseBody = objectMapper.writeValueAsString(response);
            state.applied(transferId, response.holdId(), responseBody);
            return true;
        } catch (S2RestHoldClient.S2HoldRejectedException ex) {
            HoldOperation latest = state.rejected(transferId);
            if (latest != null && "APPLIED".equals(latest.status())) return true;
            throw ex;
        } catch (S2RestHoldClient.S2HoldAuthenticationException ex) {
            HoldOperation latest = state.unknown(transferId, "AUTHENTICATION_FAILED");
            if (latest != null && "APPLIED".equals(latest.status())) return true;
            if (latest != null && "REJECTED".equals(latest.status())) {
                throw new S2RestHoldClient.S2HoldRejectedException(422, ex);
            }
            throw ex;
        } catch (S2RestHoldClient.S2HoldOutcomeUnknownException ex) {
            HoldOperation latest = state.unknown(transferId, "OUTCOME_UNKNOWN");
            if (latest != null && "APPLIED".equals(latest.status())) return true;
            if (latest != null && "REJECTED".equals(latest.status())) {
                throw new S2RestHoldClient.S2HoldRejectedException(422, ex);
            }
            throw ex;
        } catch (JsonProcessingException ex) {
            // S2 may already have committed. Keep HOLDING/UNKNOWN so the next
            // attempt replays the same key/body instead of creating a new Hold.
            state.unknown(transferId, "RESPONSE_PERSISTENCE_FAILED");
            throw new S2RestHoldClient.S2HoldOutcomeUnknownException(
                    "S2 Hold response could not be persisted", ex);
        }
    }
}
