package edu.softwarelab.starter.integration.s1;

import java.util.UUID;

import org.springframework.stereotype.Service;

/**
 * Applies S3 transfer-eligibility and credential-binding rules to the account
 * facts returned by S1. Customer-token validation remains at S1; the canonical
 * user UUID resolved by S1 /auth/me is bound to the source.owner_id returned
 * by S1 transfer-check.
 */
@Service
public class S1TransferAccountCheckService {
    private final S1AccountClient s1AccountClient;

    public S1TransferAccountCheckService(S1AccountClient s1AccountClient) {
        this.s1AccountClient = s1AccountClient;
    }

    /** Legacy/development overload. Owner binding is required when expectedOwnerId is provided. */
    public CheckedAccounts check(String sourceSheba, String destinationSheba,
                                 String customerBearerToken, long amount,
                                 String correlationId) {
        return check(sourceSheba, destinationSheba, customerBearerToken, amount,
                correlationId, null);
    }

    /** Production overload: verifies S1's auth/me identity matches the real source-account owner. */
    public CheckedAccounts check(String sourceSheba, String destinationSheba,
                                 String customerBearerToken, long amount,
                                 String correlationId, UUID expectedOwnerId) {
        if (amount <= 0) throw new IllegalArgumentException("Transfer amount must be positive");
        S1AccountClient.TransferCheckResponse result = s1AccountClient.checkTransferAccounts(
                sourceSheba, destinationSheba, customerBearerToken, correlationId);
        verifyOwnerBinding(result, expectedOwnerId);

        if (!Boolean.TRUE.equals(result.source().active())) {
            throw new TransferNotAllowedException("Source account is not active");
        }
        if (amount > result.source().limit().amount()) {
            throw new TransferNotAllowedException("Transfer amount exceeds source account limit");
        }
        if (!Boolean.TRUE.equals(result.destination().found())) {
            throw new TransferNotAllowedException("Destination account was not found by S1");
        }
        if (!Boolean.TRUE.equals(result.destination().active())) {
            throw new TransferNotAllowedException("Destination account is not active");
        }
        return new CheckedAccounts(result.source().account_id(), result.destination().account_id(),
                result.source().limit().amount(), result.source().limit().currency());
    }

    /**
     * External IBAN transfers may target another bank, so S1's contract can
     * legitimately return destination.found=false. The source must still be
     * active and the amount must remain within its configured limit. If S1
     * recognizes the destination as a LabBank account, it must be active.
     */
    public CheckedAccounts checkExternal(String sourceSheba, String destinationSheba,
                                         String customerBearerToken, long amount,
                                         String correlationId) {
        return checkExternal(sourceSheba, destinationSheba, customerBearerToken,
                amount, correlationId, null);
    }

    /** Production overload with mandatory /auth/me ↔ source-account owner binding. */
    public CheckedAccounts checkExternal(String sourceSheba, String destinationSheba,
                                         String customerBearerToken, long amount,
                                         String correlationId, UUID expectedOwnerId) {
        if (amount <= 0) throw new IllegalArgumentException("Transfer amount must be positive");
        S1AccountClient.TransferCheckResponse result = s1AccountClient.checkTransferAccounts(
                sourceSheba, destinationSheba, customerBearerToken, correlationId);
        verifyOwnerBinding(result, expectedOwnerId);

        if (!result.source().active()) {
            throw new TransferNotAllowedException("Source account is not active");
        }
        if (amount > result.source().limit().amount()) {
            throw new TransferNotAllowedException("Transfer amount exceeds source account limit");
        }
        if (Boolean.TRUE.equals(result.destination().found()) && !Boolean.TRUE.equals(result.destination().active())) {
            throw new TransferNotAllowedException("Destination account is not active");
        }
        UUID destinationId = Boolean.TRUE.equals(result.destination().found())
                ? result.destination().account_id() : null;
        return new CheckedAccounts(result.source().account_id(), destinationId,
                result.source().limit().amount(), result.source().limit().currency());
    }

    private static void verifyOwnerBinding(S1AccountClient.TransferCheckResponse response,
                                           UUID expectedOwnerId) {
        if (expectedOwnerId == null) return; // Local compatibility mode only.
        UUID sourceOwnerId = response.source().owner_id();
        if (sourceOwnerId == null) {
            throw new S1AccountClient.S1UnavailableException(
                    "S1 transfer-check response omitted source.owner_id");
        }
        if (!expectedOwnerId.equals(sourceOwnerId)) {
            throw new OwnerIdentityMismatchException();
        }
    }

    public record CheckedAccounts(UUID sourceAccountId, UUID destinationAccountId,
                                  long sourceTransferLimit, String currency) { }

    public static class TransferNotAllowedException extends RuntimeException {
        public TransferNotAllowedException(String message) { super(message); }
    }

    /** Does not disclose either credential or account owner identifier. */
    public static class OwnerIdentityMismatchException extends RuntimeException {
        public OwnerIdentityMismatchException() {
            super("S1 /auth/me identity and transfer-check source.owner_id do not match");
        }
    }
}
