package edu.softwarelab.starter.api;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonProperty;
import edu.softwarelab.starter.domain.TransferStatus;
import edu.softwarelab.starter.security.OperatorTokenValidator;
import edu.softwarelab.starter.service.OperatorReviewService;
import edu.softwarelab.starter.service.OperatorReviewService.EscalatedTransfer;
import edu.softwarelab.starter.service.OperatorReviewService.OperatorActionResult;
import edu.softwarelab.starter.service.TransferHistoryPagination;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Internal operator review endpoints for transfers escalated with
 * {@code COMPENSATION_STUCK} or {@code S5_INQUIRY_ESCALATED}.
 * Protected by fail-closed {@code S3_OPERATOR_BEARER_TOKEN} authentication.
 */
@RestController
@RequestMapping("/api/v1/operator/escalations")
public class OperatorReviewController {

    private final OperatorReviewService operatorReviewService;
    private final OperatorTokenValidator operatorTokenValidator;

    public OperatorReviewController(OperatorReviewService operatorReviewService,
                                    OperatorTokenValidator operatorTokenValidator) {
        this.operatorReviewService = operatorReviewService;
        this.operatorTokenValidator = operatorTokenValidator;
    }

    @GetMapping
    public ResponseEntity<EscalationListResponse> listEscalations(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @RequestParam(value = "limit", required = false) Integer limit) {
        operatorTokenValidator.requireOperatorToken(authorization);
        int effectiveLimit = TransferHistoryPagination.resolveLimit(limit);
        List<EscalationItemDto> items = operatorReviewService.listEscalations(effectiveLimit).stream()
                .map(EscalationItemDto::from)
                .toList();
        return ResponseEntity.ok(new EscalationListResponse(items, items.size()));
    }

    @PostMapping("/{transferId}/retry")
    public ResponseEntity<OperatorActionResponse> retry(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @PathVariable("transferId") UUID transferId,
            @Valid @RequestBody RetryRequestDto request) {
        operatorTokenValidator.requireOperatorToken(authorization);
        OperatorActionResult result = operatorReviewService.retryEscalatedTransfer(transferId, request.reason());
        return ResponseEntity.ok(OperatorActionResponse.from(result));
    }

    @PostMapping("/{transferId}/close")
    public ResponseEntity<OperatorActionResponse> close(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @PathVariable("transferId") UUID transferId,
            @Valid @RequestBody CloseRequestDto request) {
        operatorTokenValidator.requireOperatorToken(authorization);
        OperatorActionResult result = operatorReviewService.closeEscalatedTransfer(
                transferId, request.outcome(), request.reason());
        return ResponseEntity.ok(OperatorActionResponse.from(result));
    }

    public record EscalationListResponse(
            @JsonProperty("items") List<EscalationItemDto> items,
            @JsonProperty("count") int count) {}

    public record EscalationItemDto(
            @JsonProperty("transfer_id") UUID transferId,
            @JsonProperty("status") String status,
            @JsonProperty("is_internal") boolean internal,
            @JsonProperty("latest_event_type") String latestEventType,
            @JsonProperty("escalated_at") OffsetDateTime escalatedAt,
            @JsonProperty("latest_payload") String latestPayload,
            @JsonProperty("escalation_count") int escalationCount) {
        static EscalationItemDto from(EscalatedTransfer row) {
            return new EscalationItemDto(
                    row.transferId(),
                    row.status().name(),
                    row.internal(),
                    row.latestEventType(),
                    row.escalatedAt(),
                    row.latestPayloadJson(),
                    row.escalationCount()
            );
        }
    }

    public record RetryRequestDto(
            @JsonProperty("reason")
            @NotBlank(message = "reason is required")
            @Size(max = 500, message = "reason must be at most 500 characters")
            String reason) {}

    public record CloseRequestDto(
            @JsonProperty("outcome")
            @NotNull(message = "outcome is required")
            TransferStatus outcome,

            @JsonProperty("reason")
            @NotBlank(message = "reason is required")
            @Size(max = 500, message = "reason must be at most 500 characters")
            String reason) {}

    public record OperatorActionResponse(
            @JsonProperty("transfer_id") UUID transferId,
            @JsonProperty("action") String action,
            @JsonProperty("status") String status,
            @JsonProperty("reason") String reason,
            @JsonProperty("recorded_at") OffsetDateTime recordedAt) {
        static OperatorActionResponse from(OperatorActionResult result) {
            return new OperatorActionResponse(
                    result.transferId(),
                    result.action(),
                    result.status().name(),
                    result.reason(),
                    result.recordedAt()
            );
        }
    }
}
