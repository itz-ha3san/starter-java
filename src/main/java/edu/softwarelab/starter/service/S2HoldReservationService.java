package edu.softwarelab.starter.service;

import java.util.Optional;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import edu.softwarelab.starter.domain.S2HoldOperationRepository.HoldOperation;
import edu.softwarelab.starter.integration.s2.S2RestHoldClient;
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
    private final ObjectMapper objectMapper;

    public S2HoldReservationService(S2RestHoldClient client,
                                    S2HoldOperationStateService state,
                                    ObjectMapper objectMapper) {
        this.client = client;
        this.state = state;
        this.objectMapper = objectMapper;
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
            state.rejected(transferId);
            throw new S2RestHoldClient.S2HoldRejectedException(422, null);
        }

        try {
            S2RestHoldClient.HoldResponse response =
                    client.createHold(prepared.command(), prepared.transfer().correlationId());
            String responseBody = objectMapper.writeValueAsString(response);
            state.applied(transferId, response.holdId(), responseBody);
            return true;
        } catch (S2RestHoldClient.S2HoldRejectedException ex) {
            state.rejected(transferId);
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
