package edu.softwarelab.starter.api;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.UUID;

import jakarta.validation.Valid;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;

import edu.softwarelab.starter.domain.Transfer;
import edu.softwarelab.starter.security.S1CustomerIdentityResolver;
import edu.softwarelab.starter.security.ServiceTokenValidator;
import edu.softwarelab.starter.service.TransferHistoryFilter;
import edu.softwarelab.starter.service.TransferHistoryPage;
import edu.softwarelab.starter.service.TransferHistoryPagination;
import edu.softwarelab.starter.service.TransferService;

/**
 * REST entry points for the S3 Payment service.
 *
 * <p>Endpoints (per openapi/Payment.yaml):
 * <ul>
 *   <li>{@code POST /api/v1/transfers} — create a transfer, kick off the saga.</li>
 *   <li>{@code GET  /api/v1/transfers/{id}} — fetch a transfer by id.</li>
 *   <li>{@code GET  /api/v1/transfers/{id}/events} — paginated event history.</li>
 * </ul>
 *
 * <p>JSON keys are snake_case to match the OpenAPI contract. Validation is
 * enforced via jakarta.validation annotations on the request DTO.
 */
@RestController
@RequestMapping("/api/v1")
public class TransferController {

    private static final Logger log = LoggerFactory.getLogger(TransferController.class);

    private final TransferService transferService;
    private final S1CustomerIdentityResolver identityResolver;
    private final ServiceTokenValidator serviceTokenValidator;

    public TransferController(TransferService transferService,
                              S1CustomerIdentityResolver identityResolver,
                              ServiceTokenValidator serviceTokenValidator) {
        this.transferService = transferService;
        this.identityResolver = identityResolver;
        this.serviceTokenValidator = serviceTokenValidator;
    }

    /* -----------------------------------------------------------------
     * Request DTO — snake_case JSON per OpenAPI, with bean validation.
     * ----------------------------------------------------------------- */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record CreateTransferRequestDto(
            @JsonProperty("dest_iban")
            @Pattern(regexp = "^IR[0-9]{24}$", message = "dest_iban must be a valid Iranian IBAN")
            String destIban,

            @JsonProperty("amount")
            @JsonDeserialize(using = StrictIntegerAmountDeserializer.class)
            @NotNull(message = "amount is required")
            @Positive(message = "amount must be a positive integer")
            @Digits(integer = 19, fraction = 0, message = "amount must be an integer")
            @DecimalMax(value = "9223372036854775807", message = "amount exceeds the signed 64-bit range")
            BigDecimal amount,

            @JsonProperty("currency")
            @NotBlank(message = "currency is required")
            @Pattern(regexp = "^IRR$", message = "currency must be IRR")
            String currency,

            @JsonProperty("description")
            @Size(max = 256, message = "description must be at most 256 characters")
            String description,

            @JsonProperty("source_sheba")
            @NotBlank(message = "source_sheba is required for S1 account ownership validation")
            @Pattern(regexp = "^IR[0-9]{24}$", message = "source_sheba must be IR followed by 24 digits")
            String sourceSheba,

            @JsonProperty("destination_sheba")
            @Pattern(regexp = "^IR[0-9]{24}$", message = "destination_sheba must be IR followed by 24 digits")
            String destinationSheba
    ) {
        /**
         * Request-level invariants that span multiple fields. The service repeats
         * these checks so callers outside HTTP cannot bypass the policy.
         */
        @JsonIgnore
        @AssertTrue(message = "exactly one destination Sheba is required and source/destination Sheba must differ")
        public boolean isDestinationCombinationValid() {
            boolean hasInternalDestination = destinationSheba != null && !destinationSheba.isBlank();
            boolean hasExternalDestination = destIban != null && !destIban.isBlank();
            if (hasInternalDestination == hasExternalDestination) {
                return false;
            }
            if (sourceSheba == null || !sourceSheba.matches("^IR[0-9]{24}$")) return false;
            if (hasInternalDestination) {
                return destinationSheba.matches("^IR[0-9]{24}$")
                        && !sourceSheba.equals(destinationSheba);
            }
            return destIban.matches("^IR[0-9]{24}$") && !sourceSheba.equals(destIban);
        }

        public TransferService.CreateTransferRequest toServiceRequest() {
            return new TransferService.CreateTransferRequest(
                    null,
                    null,
                    destIban,
                    amount == null ? 0L : amount.longValueExact(),
                    currency,
                    description,
                    sourceSheba,
                    destinationSheba
            );
        }
    }

    /* -----------------------------------------------------------------
     * Response DTOs — snake_case JSON per OpenAPI.
     * ----------------------------------------------------------------- */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record TransferDto(
            @JsonProperty("id") UUID id,
            @JsonProperty("source_sheba") String sourceSheba,
            @JsonProperty("destination_sheba") String destinationSheba,
            @JsonProperty("dest_iban") String destIban,
            @JsonProperty("source_account_id") UUID sourceAccountId,
            @JsonProperty("dest_account_id") UUID destAccountId,
            @JsonProperty("amount") long amount,
            @JsonProperty("currency") String currency,
            @JsonProperty("status") String status,
            @JsonProperty("is_internal") boolean isInternal,
            @JsonProperty("description") String description,
            @JsonProperty("idempotency_key") String idempotencyKey,
            @JsonProperty("correlation_id") UUID correlationId,
            @JsonProperty("risk_decision") String riskDecision,
            @JsonProperty("risk_score") Integer riskScore,
            @JsonProperty("external_reference") String externalReference,
            @JsonProperty("created_at") String createdAt,
            @JsonProperty("updated_at") String updatedAt
    ) {
        public static TransferDto from(Transfer t) {
            return new TransferDto(
                    t.id(),
                    t.sourceSheba(),
                    t.destinationSheba(),
                    t.destIban(),
                    t.sourceAccountId(),
                    t.destAccountId(),
                    t.amount(),
                    t.currency(),
                    t.status() == null ? null : t.status().name(),
                    t.isInternal(),
                    t.description(),
                    t.idempotencyKey(),
                    t.correlationId(),
                    t.riskDecision(),
                    t.riskScore(),
                    t.externalReference(),
                    t.createdAt() == null ? null : DateTimeFormatter.ISO_INSTANT.format(t.createdAt().toInstant()),
                    t.updatedAt() == null ? null : DateTimeFormatter.ISO_INSTANT.format(t.updatedAt().toInstant())
            );
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record EventPageDto(
            @JsonProperty("data") List<TransferService.TransferEventDto> data,
            @JsonProperty("next_cursor") String nextCursor
    ) {
        public static EventPageDto from(TransferService.EventPage page) {
            return new EventPageDto(page.data(), page.nextCursor());
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record TransferHistoryPageDto(
            @JsonProperty("data") List<TransferDto> data,
            @JsonProperty("next_cursor") String nextCursor
    ) {
        public static TransferHistoryPageDto from(TransferHistoryPage<Transfer> page) {
            return new TransferHistoryPageDto(
                    page.data().stream().map(TransferDto::from).toList(),
                    page.cursorNext());
        }
    }

    /* -----------------------------------------------------------------
     * Endpoints
     * ----------------------------------------------------------------- */

    @PostMapping("/transfers")
    public ResponseEntity<TransferDto> createTransfer(
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestHeader(value = "X-Correlation-ID", required = false) String correlationIdHeader,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @Valid @RequestBody CreateTransferRequestDto body
    ) {
        UUID correlationId = parseCorrelationId(correlationIdHeader);
        // S1 is the only authority for its HS256 customer token. Resolve the
        // canonical user id via /auth/me and forward the same token only to
        // the read-only transfer-check operation.
        S1CustomerIdentityResolver.AuthenticatedCustomer customer =
                identityResolver.authenticate(authorization, correlationId.toString());
        UUID ownerId = customer.userId();
        String customerToken = customer.accessToken();
        // Keep transfer amounts and client-supplied idempotency values out of application logs.
        log.info("POST /transfers correlationId={}", correlationId);

        TransferService.CreateTransferRequest serviceReq = body.toServiceRequest();
        Transfer created = transferService.createTransfer(
                serviceReq, idempotencyKey, correlationId,
                customerToken, ownerId);

        URI location = ServletUriComponentsBuilder
                .fromCurrentRequest()
                .path("/{id}")
                .buildAndExpand(created.id())
                .toUri();

        return ResponseEntity
                .created(location)
                .header("X-Correlation-ID", created.correlationId().toString())
                .body(TransferDto.from(created));
    }

    @GetMapping("/transfers")
    public ResponseEntity<TransferHistoryPageDto> listTransfers(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @RequestParam(value = "from", required = false) String from,
            @RequestParam(value = "to", required = false) String to,
            @RequestParam(value = "status", required = false) List<String> statuses,
            @RequestParam(value = "cursor", required = false) String cursor,
            @RequestParam(value = "limit", required = false) Integer limit
    ) {
        if (serviceTokenValidator.matchesS6ServiceToken(authorization)) {
            TransferHistoryPagination.resolveLimit(limit);
            TransferHistoryFilter filter = TransferHistoryFilter.fromQueryParameters(from, to, statuses);
            TransferHistoryPage<Transfer> page =
                    transferService.getTransferHistoryForService(filter, cursor, limit);
            return ResponseEntity.ok(TransferHistoryPageDto.from(page));
        }
        UUID ownerId = identityResolver.authenticate(authorization, null).userId();
        TransferHistoryPagination.resolveLimit(limit);
        TransferHistoryFilter filter = TransferHistoryFilter.fromQueryParameters(from, to, statuses);
        TransferHistoryPage<Transfer> page =
                transferService.getTransferHistory(ownerId, filter, cursor, limit);
        return ResponseEntity.ok(TransferHistoryPageDto.from(page));
    }

    @GetMapping("/transfers/{id}")
    public ResponseEntity<TransferDto> getTransfer(
            @PathVariable UUID id,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization
    ) {
        UUID ownerId = identityResolver.authenticate(authorization, null).userId();
        Transfer transfer = transferService.getTransfer(id, ownerId);
        return ResponseEntity.ok(TransferDto.from(transfer));
    }

    @PostMapping("/transfers/{id}/cancel")
    public ResponseEntity<TransferDto> cancelTransfer(
            @PathVariable UUID id,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @Valid @RequestBody(required = false) CancelTransferRequestDto body
    ) {
        UUID ownerId = identityResolver.authenticate(authorization, null).userId();
        Transfer cancelled = transferService.cancelTransfer(
                id, ownerId, body == null ? null : body.reason());
        return ResponseEntity.ok(TransferDto.from(cancelled));
    }

    public record CancelTransferRequestDto(
            @JsonProperty("reason")
            @Size(max = 500, message = "reason must be at most 500 characters")
            String reason) {}

    @GetMapping("/transfers/{id}/events")
    public ResponseEntity<EventPageDto> getTransferEvents(
            @PathVariable UUID id,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @RequestParam(value = "cursor", required = false) String cursor,
            @RequestParam(value = "limit", required = false) Integer limit
    ) {
        UUID ownerId = identityResolver.authenticate(authorization, null).userId();
        TransferHistoryPagination.resolveLimit(limit);
        TransferService.EventPage page = transferService.getTransferEvents(id, cursor, limit, ownerId);
        return ResponseEntity.ok(EventPageDto.from(page));
    }

    /* ----------------------------------------------------------------- */

    /**
     * Rejects JSON strings, decimals, booleans, and floating-point literals for
     * monetary amounts instead of letting Jackson silently coerce them to integers.
     */
    static final class StrictIntegerAmountDeserializer extends JsonDeserializer<BigDecimal> {
        @Override
        public BigDecimal deserialize(JsonParser parser, DeserializationContext context) throws IOException {
            if (parser.currentToken() != JsonToken.VALUE_NUMBER_INT) {
                return (BigDecimal) context.handleUnexpectedToken(BigDecimal.class, parser);
            }
            return parser.getDecimalValue();
        }
    }

    private static UUID parseCorrelationId(String header) {
        if (header == null || header.isBlank()) {
            return UUID.randomUUID();
        }
        try {
            return UUID.fromString(header.trim());
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("X-Correlation-ID must be a valid UUID", ex);
        }
    }
}
