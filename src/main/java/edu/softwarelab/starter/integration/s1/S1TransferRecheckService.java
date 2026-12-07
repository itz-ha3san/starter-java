package edu.softwarelab.starter.integration.s1;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Set;

import edu.softwarelab.starter.domain.Transfer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * Validates S1's post-review recheck response against the persisted transfer.
 * A denied eligibility result is final and blocks financial progression;
 * missing, stale or contradictory provider data is an infrastructure failure
 * that must be retried without applying the S4 callback.
 */
@Service
public class S1TransferRecheckService {
    private static final long MAX_CHECK_AGE_SECONDS = 30;
    private static final long MAX_FUTURE_SKEW_SECONDS = 30;
    private static final Set<String> DENIAL_CODES = Set.of(
            "SOURCE_ACCOUNT_INACTIVE",
            "SOURCE_OWNER_INACTIVE",
            "DESTINATION_NOT_FOUND",
            "DESTINATION_INACTIVE",
            "DESTINATION_OWNER_INACTIVE",
            "TRANSFER_LIMIT_EXCEEDED",
            "OWNER_MISMATCH",
            "ACCOUNT_REVALIDATION_FAILED");

    private final S1TransferRecheckClient client;
    private final boolean enabled;
    private final boolean ownerAuthenticationEnabled;

    @Autowired
    public S1TransferRecheckService(
            S1TransferRecheckClient client,
            @Value("${s1.recheck.enabled:false}") boolean enabled,
            @Value("${s3.auth.enabled:false}") boolean ownerAuthenticationEnabled) {
        this.client = client;
        this.enabled = enabled;
        this.ownerAuthenticationEnabled = ownerAuthenticationEnabled;
    }

    /** Test constructor; production configuration always comes from Spring. */
    S1TransferRecheckService(S1TransferRecheckClient client,
                             boolean enabled,
                             boolean ownerAuthenticationEnabled) {
        this.client = client;
        this.enabled = enabled;
        this.ownerAuthenticationEnabled = ownerAuthenticationEnabled;
    }

    public RevalidationResult revalidate(Transfer transfer, String correlationId) {
        if (!enabled) {
            // Preserve local development only. Production Owner authentication
            // may never silently skip the second S1 authorization boundary.
            if (ownerAuthenticationEnabled) throw new ConfigurationException();
            return RevalidationResult.skipped();
        }
        if (transfer == null || transfer.ownerId() == null) {
            throw new ConfigurationException();
        }

        S1TransferRecheckClient.TransferRecheckResponse response =
                client.recheck(transfer, correlationId);
        validateProviderShape(transfer, response);

        if (!Boolean.TRUE.equals(response.eligible())) {
            String reason = response.reason_code();
            if (reason == null || !DENIAL_CODES.contains(reason)) {
                throw new S1TransferRecheckClient.ServiceUnavailableException(
                        "S1 returned an unsupported transfer-recheck denial code");
            }
            return RevalidationResult.denied(reason, response.checked_at());
        }

        if (!"OK".equals(response.reason_code())) {
            throw new S1TransferRecheckClient.ServiceUnavailableException(
                    "S1 returned an inconsistent eligible transfer-recheck response");
        }

        S1TransferRecheckClient.SourceAccount source = response.source();
        if (!Boolean.TRUE.equals(source.active())
                || !Boolean.TRUE.equals(source.owner_active())) {
            throw new S1TransferRecheckClient.ServiceUnavailableException(
                    "S1 marked an inactive source or owner as eligible");
        }
        if (source.limit().amount() < transfer.amount()) {
            throw new S1TransferRecheckClient.ServiceUnavailableException(
                    "S1 marked a transfer above the current account limit as eligible");
        }

        if (transfer.isInternal()) {
            S1TransferRecheckClient.DestinationAccount destination = response.destination();
            if (!Boolean.TRUE.equals(destination.found())
                    || !Boolean.TRUE.equals(destination.active())
                    || !Boolean.TRUE.equals(destination.owner_active())) {
                throw new S1TransferRecheckClient.ServiceUnavailableException(
                        "S1 marked an ineligible internal destination as eligible");
            }
        } else if (Boolean.TRUE.equals(response.destination().found())
                && (!Boolean.TRUE.equals(response.destination().active())
                    || !Boolean.TRUE.equals(response.destination().owner_active()))) {
            throw new S1TransferRecheckClient.ServiceUnavailableException(
                    "S1 marked an inactive recognized external destination as eligible");
        }

        return RevalidationResult.approved(response.checked_at());
    }

    private static void validateProviderShape(
            Transfer transfer,
            S1TransferRecheckClient.TransferRecheckResponse response) {
        if (response.transaction_id() == null
                || !transfer.id().equals(response.transaction_id())
                || response.eligible() == null
                || response.reason_code() == null
                || response.reason_code().isBlank()
                || response.checked_at() == null
                || response.source() == null
                || response.destination() == null) {
            throw new S1TransferRecheckClient.ServiceUnavailableException(
                    "S1 returned an incomplete transfer-recheck response");
        }

        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        OffsetDateTime checkedAt = response.checked_at().withOffsetSameInstant(ZoneOffset.UTC);
        if (checkedAt.isAfter(now.plusSeconds(MAX_FUTURE_SKEW_SECONDS))
                || checkedAt.isBefore(now.minusSeconds(MAX_CHECK_AGE_SECONDS))) {
            throw new S1TransferRecheckClient.ServiceUnavailableException(
                    "S1 transfer-recheck response is stale or has an invalid timestamp");
        }

        S1TransferRecheckClient.SourceAccount source = response.source();
        if (source.account_id() == null || source.owner_id() == null
                || source.active() == null || source.owner_active() == null
                || source.limit() == null || source.limit().amount() <= 0
                || !"IRR".equals(source.limit().currency())) {
            throw new S1TransferRecheckClient.ServiceUnavailableException(
                    "S1 returned incomplete source account facts during revalidation");
        }
        if (!transfer.sourceAccountId().equals(source.account_id())) {
            throw new S1TransferRecheckClient.ServiceUnavailableException(
                    "S1 transfer-recheck source account does not match the persisted transfer");
        }

        if (!transfer.ownerId().equals(source.owner_id())) {
            // This is a definitive security mismatch from the authenticated
            // provider, so it blocks the transfer instead of being retried.
            throw new OwnerMismatchException();
        }

        S1TransferRecheckClient.DestinationAccount destination = response.destination();
        if (destination.found() == null) {
            throw new S1TransferRecheckClient.ServiceUnavailableException(
                    "S1 returned an incomplete destination account result");
        }

        if (transfer.isInternal()) {
            if (destination.found()) {
                if (destination.account_id() == null
                        || !transfer.destAccountId().equals(destination.account_id())
                        || destination.active() == null
                        || destination.owner_active() == null) {
                    throw new S1TransferRecheckClient.ServiceUnavailableException(
                            "S1 returned inconsistent internal destination facts");
                }
            } else if (destination.account_id() != null
                    || destination.active() != null
                    || destination.owner_active() != null) {
                throw new S1TransferRecheckClient.ServiceUnavailableException(
                        "S1 returned fields for a destination marked not found");
            }
        } else {
            if (destination.found()) {
                if (destination.account_id() == null
                        || destination.active() == null
                        || destination.owner_active() == null) {
                    throw new S1TransferRecheckClient.ServiceUnavailableException(
                            "S1 returned incomplete facts for a recognized external destination");
                }
            } else if (destination.account_id() != null
                    || destination.active() != null
                    || destination.owner_active() != null) {
                throw new S1TransferRecheckClient.ServiceUnavailableException(
                        "S1 returned destination fields while marking it not found");
            }
        }
    }

    public record RevalidationResult(boolean performed, boolean eligible,
                                     String reasonCode, OffsetDateTime checkedAt) {
        public static RevalidationResult skipped() {
            return new RevalidationResult(false, true, "DEVELOPMENT_RECHECK_DISABLED", null);
        }
        public static RevalidationResult approved(OffsetDateTime checkedAt) {
            return new RevalidationResult(true, true, "OK", checkedAt);
        }
        public static RevalidationResult denied(String reasonCode, OffsetDateTime checkedAt) {
            return new RevalidationResult(true, false, reasonCode, checkedAt);
        }
    }

    public static class ConfigurationException extends RuntimeException {
        public ConfigurationException() {
            super("S1 service-to-service transfer revalidation is required but not configured");
        }
    }

    public static class OwnerMismatchException extends RuntimeException {
        public OwnerMismatchException() {
            super("S1 revalidation confirmed that the persisted owner does not own the source account");
        }
    }
}
