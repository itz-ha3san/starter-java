package edu.softwarelab.starter.service;

import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import edu.softwarelab.starter.domain.S2RestOperationRepository;
import edu.softwarelab.starter.domain.S2RestOperationRepository.RestOperation;
import edu.softwarelab.starter.integration.s2.S2RestOperationsClient;
import edu.softwarelab.starter.integration.s2.S2RestOperationsClient.CaptureCommand;
import edu.softwarelab.starter.integration.s2.S2RestOperationsClient.CaptureResponse;
import edu.softwarelab.starter.integration.s2.S2RestOperationsClient.HoldResponse;
import edu.softwarelab.starter.integration.s2.S2RestOperationsClient.JournalEntryResponse;
import edu.softwarelab.starter.integration.s2.S2RestOperationsClient.ReleaseCommand;
import edu.softwarelab.starter.integration.s2.S2RestOperationsClient.ReverseCommand;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Persists the exact identity of each S2 REST mutation before making the HTTP
 * request. Network I/O is deliberately outside database transactions.
 */
@Service
public class S2RestMutationService {
    private final S2RestOperationsClient client;
    private final S2RestOperationRepository operations;
    private final ObjectMapper mapper;

    public S2RestMutationService(S2RestOperationsClient client,
                                 S2RestOperationRepository operations,
                                 ObjectMapper mapper) {
        this.client = client;
        this.operations = operations;
        this.mapper = mapper;
    }

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public HoldResponse release(UUID transferId, UUID holdId, UUID correlationId, String reason) {
        ReleaseCommand command = client.prepareRelease(transferId, holdId, reason);
        RestOperation operation = operations.prepare(transferId, correlationId, "RELEASE", command.idempotencyKey(),
                holdId, command.requestBody());
        return execute(operation, correlationId,
                () -> client.release(command, correlationId),
                HoldResponse.class, HoldResponse::holdId);
    }

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public CaptureResponse capture(UUID transferId, UUID holdId, UUID destinationAccountId,
                                   boolean internal, String description, UUID correlationId) {
        CaptureCommand command = client.prepareCapture(
                transferId, holdId, internal, destinationAccountId, description);
        RestOperation operation = operations.prepare(transferId, correlationId, "CAPTURE", command.idempotencyKey(),
                holdId, command.requestBody());
        return execute(operation, correlationId,
                () -> client.capture(command, correlationId),
                CaptureResponse.class, response -> response.entry().entryId());
    }

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public JournalEntryResponse reverse(UUID transferId, UUID originalEntryId,
                                        String reason, String caseId, UUID correlationId) {
        ReverseCommand command = client.prepareReverse(transferId, originalEntryId, reason, caseId);
        RestOperation operation = operations.prepare(transferId, correlationId, "REVERSE", command.idempotencyKey(),
                originalEntryId, command.requestBody());
        return execute(operation, correlationId,
                () -> client.reverse(command, correlationId),
                JournalEntryResponse.class, JournalEntryResponse::entryId);
    }

    public com.fasterxml.jackson.databind.JsonNode inquireTransfer(UUID transferId, UUID correlationId) {
        return client.inquireTransfer(transferId, correlationId);
    }

    public S2RestOperationsClient.OperationReceipt inquireOperation(
            S2RestOperationsClient.Operation operation, String idempotencyKey, UUID correlationId) {
        return client.inquireOperation(operation, idempotencyKey, correlationId);
    }

    /**
     * Reconciles one persisted PENDING/UNKNOWN mutation from S2's idempotency receipt.
     * A missing receipt is not a definitive rejection and leaves the operation UNKNOWN.
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public RestOperation recoverOperation(UUID transferId, String operationName) {
        if (transferId == null || operationName == null || operationName.isBlank()) {
            throw new IllegalArgumentException("Transfer ID and operation are required for S2 recovery");
        }
        String normalizedOperation = operationName.toUpperCase(java.util.Locale.ROOT);
        RestOperation persisted = operations.find(transferId, normalizedOperation)
                .orElseThrow(() -> new IllegalArgumentException("No persisted S2 REST operation for transfer"));
        if ("APPLIED".equals(persisted.status()) || "REJECTED".equals(persisted.status())) return persisted;

        final S2RestOperationsClient.OperationReceipt receipt;
        try {
            receipt = client.inquireOperation(
                    S2RestOperationsClient.Operation.valueOf(normalizedOperation),
                    persisted.idempotencyKey(), persisted.correlationId());
        } catch (S2RestOperationsClient.S2InquiryNotFoundException ex) {
            return operations.markUnknown(transferId, normalizedOperation, "INQUIRY_NOT_FOUND_OR_NOT_COMMITTED");
        }

        try {
            Object typedResponse = decodeAndValidateReceipt(persisted, receipt);
            String responseBody = mapper.writeValueAsString(typedResponse);
            UUID resultResourceId = resultResourceId(normalizedOperation, typedResponse);
            return operations.markApplied(transferId, normalizedOperation, resultResourceId, responseBody);
        } catch (JsonProcessingException | RuntimeException ex) {
            RestOperation latest = markUnknownSafely(persisted, "INQUIRY_RECEIPT_INVALID", ex);
            if ("APPLIED".equals(latest.status()) || "REJECTED".equals(latest.status())) return latest;
            throw new S2RestOperationsClient.S2RestOutcomeUnknownException(
                    "S2 inquiry receipt could not safely reconcile the persisted mutation", ex);
        }
    }

    private Object decodeAndValidateReceipt(RestOperation operation,
            S2RestOperationsClient.OperationReceipt receipt) throws JsonProcessingException {
        if (receipt == null || receipt.response() == null || !receipt.response().isObject()) {
            throw new IllegalArgumentException("S2 inquiry receipt is missing the original response object");
        }
        if (receipt.transfer() == null || !receipt.transfer().isObject()
                || !operation.transferId().toString()
                        .equals(receipt.transfer().path("transfer_id").asText(null))) {
            throw new IllegalArgumentException(
                    "S2 inquiry receipt transfer snapshot does not match the persisted transfer");
        }
        return switch (operation.operation()) {
            case "RELEASE" -> client.validateReleaseResponse(
                    mapper.treeToValue(receipt.response(), HoldResponse.class),
                    operation.transferId(), operation.resourceId());
            case "CAPTURE" -> {
                CaptureCommandIdentity identity = mapper.readValue(
                        operation.requestBody(), CaptureCommandIdentity.class);
                yield client.validateCaptureResponse(
                        mapper.treeToValue(receipt.response(), CaptureResponse.class),
                        operation.transferId(), operation.resourceId(),
                        identity.transferType(), operation.correlationId());
            }
            case "REVERSE" -> client.validateReverseResponse(
                    mapper.treeToValue(receipt.response(), JournalEntryResponse.class),
                    operation.transferId(), operation.resourceId(), operation.correlationId());
            default -> throw new IllegalArgumentException("Unsupported persisted S2 REST operation");
        };
    }

    private static UUID resultResourceId(String operation, Object response) {
        return switch (operation) {
            case "RELEASE" -> ((HoldResponse) response).holdId();
            case "CAPTURE" -> ((CaptureResponse) response).entry().entryId();
            case "REVERSE" -> ((JournalEntryResponse) response).entryId();
            default -> throw new IllegalArgumentException("Unsupported persisted S2 REST operation");
        };
    }

    private record CaptureCommandIdentity(
            @com.fasterxml.jackson.annotation.JsonProperty("transfer_type") S2RestOperationsClient.TransferType transferType) { }

    private <T> T execute(RestOperation persisted, UUID correlationId,
                          Supplier<T> dispatch, Class<T> responseType,
                          Function<T, UUID> resultId) {
        if (correlationId == null) throw new IllegalArgumentException("S2 correlation ID is required");
        if ("APPLIED".equals(persisted.status())) return readResponse(persisted, responseType);
        if ("REJECTED".equals(persisted.status())) throw rejected(persisted);

        try {
            T response = dispatch.get();
            String responseBody = mapper.writeValueAsString(response);
            RestOperation applied = operations.markApplied(persisted.transferId(), persisted.operation(),
                    resultId.apply(response), responseBody);
            if (!"APPLIED".equals(applied.status())) {
                throw new IllegalStateException("S2 operation result did not become APPLIED");
            }
            return readResponse(applied, responseType);
        } catch (S2RestOperationsClient.S2RestRetryableMutationException ex) {
            // v2 allows Reverse/INSUFFICIENT_FUNDS to be retried with the same
            // persisted key/body after liquidity is restored; never mark it terminal.
            RestOperation latest = markUnknownSafely(persisted,
                    "RETRYABLE_NO_EFFECT_" + ex.httpStatus() + ":" + ex.code(), ex);
            return resolveConcurrentResultOrThrow(latest, responseType, ex);
        } catch (S2RestOperationsClient.S2RestMutationRejectedException ex) {
            RestOperation latest = operations.markRejected(persisted.transferId(), persisted.operation(),
                    ex.httpStatus() + ":" + ex.code());
            if ("APPLIED".equals(latest.status())) return readResponse(latest, responseType);
            throw ex;
        } catch (S2RestOperationsClient.S2RestAuthenticationException ex) {
            RestOperation latest = markUnknownSafely(persisted,
                    "AUTHENTICATION_FAILED_HTTP_" + ex.httpStatus(), ex);
            return resolveConcurrentResultOrThrow(latest, responseType, ex);
        } catch (S2RestOperationsClient.S2RestOutcomeUnknownException ex) {
            RestOperation latest = markUnknownSafely(persisted, "OUTCOME_UNKNOWN", ex);
            return resolveConcurrentResultOrThrow(latest, responseType, ex);
        } catch (JsonProcessingException ex) {
            RestOperation latest = markUnknownSafely(persisted, "RESPONSE_PERSISTENCE_FAILED", ex);
            return resolveConcurrentResultOrThrow(latest, responseType,
                    new S2RestOperationsClient.S2RestOutcomeUnknownException(
                            "S2 may have committed but its response could not be persisted", ex));
        } catch (RuntimeException ex) {
            RestOperation latest = markUnknownSafely(persisted, "RESULT_PERSISTENCE_UNKNOWN", ex);
            return resolveConcurrentResultOrThrow(latest, responseType,
                    new S2RestOperationsClient.S2RestOutcomeUnknownException(
                            "S2 may have committed but S3 could not persist the operation result", ex));
        }
    }

    private RestOperation markUnknownSafely(RestOperation persisted, String reason, Throwable original) {
        try {
            RestOperation updated = operations.markUnknown(
                    persisted.transferId(), persisted.operation(), reason);
            // Repository implementations must return the persisted row; retaining the
            // original snapshot is a defensive fallback for adapters/mocks that return null.
            return updated == null ? persisted : updated;
        } catch (RuntimeException persistenceFailure) {
            original.addSuppressed(persistenceFailure);
            // The row remains PENDING/UNKNOWN and can be recovered by replaying the
            // exact persisted key and body once the database is available again.
            return persisted;
        }
    }

    private <T> T resolveConcurrentResultOrThrow(RestOperation latest, Class<T> responseType,
                                                  RuntimeException original) {
        if ("APPLIED".equals(latest.status())) return readResponse(latest, responseType);
        if ("REJECTED".equals(latest.status())) throw rejected(latest);
        throw original;
    }

    private <T> T readResponse(RestOperation operation, Class<T> responseType) {
        try {
            return mapper.readValue(operation.responseBody(), responseType);
        } catch (JsonProcessingException | IllegalArgumentException ex) {
            throw new S2RestOperationsClient.S2RestOutcomeUnknownException(
                    "Persisted S2 " + operation.operation() + " response cannot be decoded", ex);
        }
    }

    private static S2RestOperationsClient.S2RestMutationRejectedException rejected(RestOperation operation) {
        String value = Optional.ofNullable(operation.lastError()).orElse("UNKNOWN");
        int separator = value.indexOf(':');
        if (separator > 0) {
            try {
                int status = Integer.parseInt(value.substring(0, separator));
                return new S2RestOperationsClient.S2RestMutationRejectedException(
                        status, value.substring(separator + 1), null);
            } catch (NumberFormatException ignored) {
                // Fall through to a safe generic rejection.
            }
        }
        return new S2RestOperationsClient.S2RestMutationRejectedException(409, value, null);
    }
}
