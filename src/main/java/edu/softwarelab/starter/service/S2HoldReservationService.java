package edu.softwarelab.starter.service;

import java.util.Objects;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import edu.softwarelab.starter.domain.S2HoldOperationRepository;
import edu.softwarelab.starter.domain.S2HoldOperationRepository.HoldOperation;
import edu.softwarelab.starter.domain.Transfer;
import edu.softwarelab.starter.integration.s2.S2RestHoldClient;
import org.springframework.stereotype.Service;

/**
 * Persists the stable Hold request before calling S2 and records the confirmed
 * Hold reference/result. Ambiguous outcomes remain recoverable with the same
 * key and byte-identical request body.
 *
 * <p>This service is deliberately separate from the current Kafka Saga
 * dispatcher. The S2 v2 REST deployment and private service credential must be
 * configured before a caller selects this transport.
 */
@Service
public class S2HoldReservationService {
    private final S2RestHoldClient client;
    private final S2HoldOperationRepository operations;
    private final ObjectMapper objectMapper;

    public S2HoldReservationService(S2RestHoldClient client,
                                    S2HoldOperationRepository operations,
                                    ObjectMapper objectMapper) {
        this.client = client;
        this.operations = operations;
        this.objectMapper = objectMapper;
    }

    public HoldOperation reserve(Transfer transfer) {
        Objects.requireNonNull(transfer, "transfer is required");
        if (transfer.sourceAccountId() == null) {
            throw new IllegalArgumentException("S2 REST Hold requires the resolved source account UUID");
        }

        S2RestHoldClient.HoldCommand command = client.prepareHold(
                transfer.sourceAccountId(), transfer.amount(), transfer.currency(), transfer.id());
        HoldOperation persisted = operations.prepare(
                transfer.id(), command.idempotencyKey(), command.requestBody());

        if ("APPLIED".equals(persisted.status())) return persisted;
        if ("REJECTED".equals(persisted.status())) {
            throw new S2RestHoldClient.S2HoldRejectedException(422, null);
        }

        try {
            S2RestHoldClient.HoldResponse response = client.createHold(command, transfer.correlationId());
            String responseBody = objectMapper.writeValueAsString(response);
            return operations.markApplied(transfer.id(), response.holdId(), responseBody);
        } catch (S2RestHoldClient.S2HoldRejectedException ex) {
            operations.markRejected(transfer.id(), "INSUFFICIENT_FUNDS");
            throw ex;
        } catch (S2RestHoldClient.S2HoldAuthenticationException ex) {
            operations.markUnknown(transfer.id(), "AUTHENTICATION_FAILED");
            throw ex;
        } catch (S2RestHoldClient.S2HoldOutcomeUnknownException ex) {
            operations.markUnknown(transfer.id(), "OUTCOME_UNKNOWN");
            throw ex;
        } catch (JsonProcessingException ex) {
            // The provider may already have committed the Hold. Keep the durable
            // operation unresolved so a later retry can replay the same request.
            operations.markUnknown(transfer.id(), "RESPONSE_PERSISTENCE_FAILED");
            throw new S2RestHoldClient.S2HoldOutcomeUnknownException(
                    "S2 Hold response could not be persisted", ex);
        }
    }
}
