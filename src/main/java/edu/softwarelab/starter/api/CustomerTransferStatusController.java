package edu.softwarelab.starter.api;

import java.time.format.DateTimeFormatter;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import edu.softwarelab.starter.domain.Transfer;
import edu.softwarelab.starter.domain.TransferRepository;
import edu.softwarelab.starter.domain.TransferStatus;
import edu.softwarelab.starter.config.CorrelationIdFilter;
import edu.softwarelab.starter.security.S1CustomerIdentityResolver;
import org.slf4j.MDC;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Authenticated customer-facing transfer status inquiry. */
@RestController
@RequestMapping("/api/v1/customer/transfers")
public class CustomerTransferStatusController {

    private final TransferRepository transferRepository;
    private final S1CustomerIdentityResolver identityResolver;

    public CustomerTransferStatusController(
            TransferRepository transferRepository,
            S1CustomerIdentityResolver identityResolver) {
        this.transferRepository = transferRepository;
        this.identityResolver = identityResolver;
    }

    public enum PublicStatus {
        PENDING, UNDER_REVIEW, UNKNOWN, SUCCEEDED, FAILED, REVERSED
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record CustomerTransferStatusDto(
            @JsonProperty("id") UUID id,
            @JsonProperty("amount") long amount,
            @JsonProperty("currency") String currency,
            @JsonProperty("status") PublicStatus status,
            @JsonProperty("reason_code") String reasonCode,
            @JsonProperty("is_final") boolean isFinal,
            @JsonProperty("last_updated_at") String lastUpdatedAt) {

        static CustomerTransferStatusDto from(Transfer transfer) {
            PublicStatus status = mapStatus(transfer);
            return new CustomerTransferStatusDto(
                    transfer.id(),
                    transfer.amount(),
                    transfer.currency(),
                    status,
                    customerReasonCode(transfer, status),
                    status == PublicStatus.SUCCEEDED
                            || status == PublicStatus.FAILED
                            || status == PublicStatus.REVERSED,
                    transfer.updatedAt() == null ? null
                            : DateTimeFormatter.ISO_INSTANT.format(transfer.updatedAt().toInstant()));
        }
    }

    @GetMapping("/{id}/status")
    public ResponseEntity<CustomerTransferStatusDto> getStatus(
            @PathVariable UUID id,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization) {
        String correlationId = MDC.get(CorrelationIdFilter.MDC_KEY);
        if (correlationId == null || correlationId.isBlank()) {
            correlationId = UUID.randomUUID().toString();
        }
        UUID ownerId = identityResolver.authenticate(authorization, correlationId).userId();
        Transfer transfer = transferRepository.findByIdAndOwnerId(id, ownerId)
                .orElseThrow(() -> new java.util.NoSuchElementException("Transfer not found"));
        return ResponseEntity.ok(CustomerTransferStatusDto.from(transfer));
    }

    private static PublicStatus mapStatus(Transfer transfer) {
        if (transfer == null || transfer.status() == null) return PublicStatus.UNKNOWN;
        return switch (transfer.status()) {
            case SETTLED -> PublicStatus.SUCCEEDED;
            case REVERSED -> PublicStatus.REVERSED;
            case FAILED, RISK_REJECTED, HOLD_FAILED -> PublicStatus.FAILED;
            case RISK_MANUAL_REVIEW -> hasVerifiedManualReview(transfer)
                    ? PublicStatus.UNDER_REVIEW : PublicStatus.UNKNOWN;
            case PENDING, RISK_CHECKING, RISK_APPROVED, HOLDING, FUNDS_RESERVED,
                    CLEARING, EXECUTING, COMPENSATING -> PublicStatus.PENDING;
        };
    }

    private static boolean hasVerifiedManualReview(Transfer transfer) {
        return transfer.riskDecisionId() != null
                && ("REVIEW".equals(transfer.riskDecision())
                    || "MANUAL_REVIEW".equals(transfer.riskDecision()));
    }

    private static String customerReasonCode(Transfer transfer, PublicStatus status) {
        if (status != PublicStatus.FAILED) return null;
        String reason = transfer.failureReason();
        if (reason == null || reason.isBlank()) return null;
        return switch (reason) {
            case "REVIEW_EXPIRED" -> "REVIEW_EXPIRED";
            default -> null;
        };
    }
}
