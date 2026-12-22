package edu.softwarelab.starter.service;

import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import edu.softwarelab.starter.domain.S2RestOperationRepository;
import edu.softwarelab.starter.domain.S2RestOperationRepository.RestOperation;
import edu.softwarelab.starter.domain.S2HoldOperationRepository;
import edu.softwarelab.starter.domain.S2HoldOperationRepository.HoldOperation;
import edu.softwarelab.starter.domain.Transfer;
import edu.softwarelab.starter.domain.TransferRepository;
import edu.softwarelab.starter.integration.s2.S2RestOperationsClient;
import edu.softwarelab.starter.integration.s2.S2RestOperationsClient.CaptureCommand;
import edu.softwarelab.starter.integration.s2.S2RestOperationsClient.CaptureResponse;
import edu.softwarelab.starter.integration.s2.S2RestOperationsClient.HoldResponse;
import edu.softwarelab.starter.integration.s2.S2RestOperationsClient.ReleaseCommand;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Persists the exact identity of each S2 REST Capture/Release mutation before
 * making the HTTP request. Reversals are S6-owned and never dispatched by S3.
 */
@Service
public class S2RestMutationService {
    private final S2RestOperationsClient client;
    private final S2RestOperationRepository operations;
    private final TransferRepository transfers;
    private final S2HoldOperationRepository holdOperations;
    private final ObjectMapper mapper;
    private final UUID clearingAccountId;

    @Autowired
    public S2RestMutationService(S2RestOperationsClient client,
                                 S2RestOperationRepository operations,
                                 TransferRepository transfers,
                                 S2HoldOperationRepository holdOperations,
                                 ObjectMapper mapper,
                                 @Value("${s2.rest.clearing-account-id:}") String clearingAccountId) {
        this.client = client;
        this.operations = operations;
        this.transfers = transfers;
        this.holdOperations = holdOperations;
        this.mapper = mapper;
        this.clearingAccountId = parseOptionalUuid(clearingAccountId);
    }

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public HoldResponse release(UUID transferId, UUID holdId, UUID correlationId, String reason) {
        Transfer transfer = requireTransferFacts(transferId, correlationId);
        requirePersistedAppliedHold(transfer, holdId);
        ReleaseCommand command = client.prepareRelease(transferId, holdId, reason);
        RestOperation operation = operations.prepare(transferId, correlationId, "RELEASE", command.idempotencyKey(),
                holdId, command.requestBody());
        return execute(operation, correlationId,
                () -> client.release(command, correlationId),
                response -> validateRelease(response, transfer, holdId),
                HoldResponse.class, HoldResponse::holdId);
    }

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public CaptureResponse capture(UUID transferId, UUID holdId, UUID destinationAccountId,
                                   boolean internal, String description, UUID correlationId) {
        Transfer transfer = requireTransferFacts(transferId, correlationId);
        requirePersistedAppliedHold(transfer, holdId);
        if (internal != transfer.isInternal()
                || (internal && !java.util.Objects.equals(destinationAccountId, transfer.destAccountId()))
                || (!internal && destinationAccountId != null)) {
            throw new IllegalArgumentException("S2 Capture intent differs from the immutable transfer destination");
        }
        UUID counterpartyAccountId = expectedCaptureCounterparty(transfer);
        CaptureCommand command = client.prepareCapture(
                transferId, holdId, internal, destinationAccountId, description);
        RestOperation operation = operations.prepare(transferId, correlationId, "CAPTURE", command.idempotencyKey(),
                holdId, command.requestBody());
        return execute(operation, correlationId,
                () -> client.capture(command, correlationId),
                response -> validateCapture(response, transfer, holdId, correlationId, counterpartyAccountId),
                CaptureResponse.class, response -> response.entry().entryId());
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
        Transfer transfer = requireTransferFacts(operation.transferId(), operation.correlationId());
        requirePersistedAppliedHold(transfer, operation.resourceId());
        return switch (operation.operation()) {
            case "RELEASE" -> validateRelease(
                    mapper.treeToValue(receipt.response(), HoldResponse.class),
                    transfer, operation.resourceId());
            case "CAPTURE" -> {
                CaptureCommandIdentity identity = mapper.readValue(
                        operation.requestBody(), CaptureCommandIdentity.class);
                if (identity.transferType() != (transfer.isInternal()
                        ? S2RestOperationsClient.TransferType.INTERNAL
                        : S2RestOperationsClient.TransferType.EXTERNAL)
                        || (transfer.isInternal()
                            && !java.util.Objects.equals(identity.destinationAccountId(), transfer.destAccountId()))
                        || (!transfer.isInternal() && identity.destinationAccountId() != null)) {
                    throw new IllegalArgumentException("Persisted S2 Capture command differs from transfer intent");
                }
                UUID counterpartyAccountId = expectedCaptureCounterparty(transfer);
                yield validateCapture(
                        mapper.treeToValue(receipt.response(), CaptureResponse.class),
                        transfer, operation.resourceId(), operation.correlationId(), counterpartyAccountId);
            }
            default -> throw new IllegalArgumentException("Unsupported persisted S2 REST operation");
        };
    }

    private static UUID resultResourceId(String operation, Object response) {
        return switch (operation) {
            case "RELEASE" -> ((HoldResponse) response).holdId();
            case "CAPTURE" -> ((CaptureResponse) response).entry().entryId();
            default -> throw new IllegalArgumentException("Unsupported persisted S2 REST operation");
        };
    }

    private record CaptureCommandIdentity(
            @com.fasterxml.jackson.annotation.JsonProperty("transfer_type") S2RestOperationsClient.TransferType transferType,
            @com.fasterxml.jackson.annotation.JsonProperty("destination_account_id") UUID destinationAccountId) { }

    private <T> T execute(RestOperation persisted, UUID correlationId,
                          Supplier<T> dispatch, Function<T, T> validate,
                          Class<T> responseType, Function<T, UUID> resultId) {
        if (correlationId == null) throw new IllegalArgumentException("S2 correlation ID is required");
        if ("APPLIED".equals(persisted.status())) return validate.apply(readResponse(persisted, responseType));
        if ("REJECTED".equals(persisted.status())) throw rejected(persisted);

        try {
            // Validate provider facts against S3's immutable transfer/Hold identity
            // before persisting APPLIED. Invalid receipts remain UNKNOWN and recoverable.
            T response = validate.apply(dispatch.get());
            String responseBody = mapper.writeValueAsString(response);
            RestOperation applied = operations.markApplied(persisted.transferId(), persisted.operation(),
                    resultId.apply(response), responseBody);
            if (!"APPLIED".equals(applied.status())) {
                throw new IllegalStateException("S2 operation result did not become APPLIED");
            }
            return validate.apply(readResponse(applied, responseType));
        } catch (S2RestOperationsClient.S2RestMutationRejectedException ex) {
            RestOperation latest = operations.markRejected(persisted.transferId(), persisted.operation(),
                    ex.httpStatus() + ":" + ex.code());
            if ("APPLIED".equals(latest.status())) {
                return validate.apply(readResponse(latest, responseType));
            }
            throw ex;
        } catch (S2RestOperationsClient.S2RestAuthenticationException ex) {
            RestOperation latest = markUnknownSafely(persisted,
                    "AUTHENTICATION_FAILED_HTTP_" + ex.httpStatus(), ex);
            return resolveConcurrentResultOrThrow(latest, responseType, validate, ex);
        } catch (S2RestOperationsClient.S2RestOutcomeUnknownException ex) {
            RestOperation latest = markUnknownSafely(persisted, "OUTCOME_UNKNOWN", ex);
            return resolveConcurrentResultOrThrow(latest, responseType, validate, ex);
        } catch (JsonProcessingException ex) {
            RestOperation latest = markUnknownSafely(persisted, "RESPONSE_PERSISTENCE_FAILED", ex);
            return resolveConcurrentResultOrThrow(latest, responseType, validate,
                    new S2RestOperationsClient.S2RestOutcomeUnknownException(
                            "S2 may have committed but its response could not be persisted", ex));
        } catch (RuntimeException ex) {
            RestOperation latest = markUnknownSafely(persisted, "RESULT_PERSISTENCE_UNKNOWN", ex);
            return resolveConcurrentResultOrThrow(latest, responseType, validate,
                    new S2RestOperationsClient.S2RestOutcomeUnknownException(
                            "S2 may have committed but S3 could not persist the operation result", ex));
        }
    }

    private Transfer requireTransferFacts(UUID transferId, UUID correlationId) {
        if (transferId == null || correlationId == null) {
            throw new IllegalArgumentException("S2 mutation requires transfer and correlation IDs");
        }
        Transfer transfer = transfers.findById(transferId).orElseThrow(() ->
                new S2RestOperationsClient.S2RestOutcomeUnknownException(
                        "S2 mutation cannot be bound to a persisted S3 transfer"));
        if (!transferId.equals(transfer.id())
                || !correlationId.equals(transfer.correlationId())
                || transfer.sourceAccountId() == null
                || transfer.amount() <= 0
                || !"IRR".equals(transfer.currency())) {
            throw new S2RestOperationsClient.S2RestOutcomeUnknownException(
                    "Persisted S3 transfer facts are incomplete or inconsistent for S2 mutation");
        }
        return transfer;
    }

    private void requirePersistedAppliedHold(Transfer transfer, UUID expectedHoldId) {
        if (expectedHoldId == null) {
            throw new IllegalArgumentException("Persisted S2 Hold ID is required");
        }
        HoldOperation hold = holdOperations.findByTransferId(transfer.id()).orElse(null);
        if (hold == null || !"APPLIED".equals(hold.status())
                || !transfer.id().equals(hold.transferId())
                || !expectedHoldId.equals(hold.holdId())) {
            throw new S2RestOperationsClient.S2RestOutcomeUnknownException(
                    "S2 mutation does not match a persisted applied Hold");
        }

        final HoldResponse receipt;
        try {
            receipt = mapper.readValue(hold.responseBody(), HoldResponse.class);
        } catch (Exception ex) {
            throw new S2RestOperationsClient.S2RestOutcomeUnknownException(
                    "Persisted S2 Hold receipt cannot be decoded", ex);
        }
        if (receipt == null || !expectedHoldId.equals(receipt.holdId())
                || !transfer.id().equals(receipt.transferId())
                || !transfer.sourceAccountId().equals(receipt.accountId())
                || receipt.amount() == null || receipt.amount().amount() != transfer.amount()
                || !"IRR".equals(receipt.amount().currency())
                || !"ACTIVE".equals(receipt.status())) {
            throw new S2RestOperationsClient.S2RestOutcomeUnknownException(
                    "Persisted S2 Hold receipt does not match immutable S3 transfer facts");
        }
    }

    private HoldResponse validateRelease(HoldResponse response, Transfer transfer, UUID holdId) {
        return client.validateReleaseResponse(response, transfer.id(), holdId,
                transfer.sourceAccountId(), transfer.amount());
    }

    private UUID expectedCaptureCounterparty(Transfer transfer) {
        UUID counterparty = transfer.isInternal() ? transfer.destAccountId() : clearingAccountId;
        if (counterparty == null || counterparty.equals(transfer.sourceAccountId())) {
            throw new S2RestOperationsClient.S2RestOutcomeUnknownException(
                    transfer.isInternal()
                            ? "Internal transfer destination account is missing"
                            : "S2 REST external Capture requires the configured CLEARING account UUID");
        }
        return counterparty;
    }

    private CaptureResponse validateCapture(CaptureResponse response, Transfer transfer,
                                            UUID holdId, UUID correlationId,
                                            UUID expectedCounterpartyAccountId) {
        return client.validateCaptureResponse(response, transfer.id(), holdId,
                transfer.isInternal() ? S2RestOperationsClient.TransferType.INTERNAL
                        : S2RestOperationsClient.TransferType.EXTERNAL,
                correlationId, transfer.sourceAccountId(), expectedCounterpartyAccountId, transfer.amount());
    }

    private static UUID parseOptionalUuid(String value) {
        if (value == null || value.isBlank()) return null;
        try {
            UUID parsed = UUID.fromString(value);
            if (!parsed.toString().equals(value)) {
                throw new IllegalStateException("S2_REST_CLEARING_ACCOUNT_ID must be a canonical UUID");
            }
            return parsed;
        } catch (IllegalArgumentException ex) {
            throw new IllegalStateException("S2_REST_CLEARING_ACCOUNT_ID must be a canonical UUID", ex);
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
                                                  Function<T, T> validate,
                                                  RuntimeException original) {
        if ("APPLIED".equals(latest.status())) {
            return validate.apply(readResponse(latest, responseType));
        }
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
