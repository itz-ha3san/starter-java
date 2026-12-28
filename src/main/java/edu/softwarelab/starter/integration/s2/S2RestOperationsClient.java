package edu.softwarelab.starter.integration.s2;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import edu.softwarelab.starter.integration.OutboundHttpRetry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

/**
 * Consumer-side S2 v3 REST adapter for Hold/Capture/Release and read-only
 * transfer/operation inquiries. Reverse is deliberately absent: S6 owns the
 * human-approved reversal boundary and uses its own ledger.reverse identity.
 */
@Component
public class S2RestOperationsClient {
    public static final String HOLDS_PATH = "/api/v1/holds";
    public static final String TRANSFERS_INQUIRY_PATH = "/api/v1/transfers/{transferId}/operations";
    public static final String OPERATIONS_INQUIRY_PATH = "/api/v1/operations";
    private static final ObjectMapper WIRE_MAPPER = new ObjectMapper();

    private final RestClient restClient;
    private final int maxAttempts;
    private final String serviceToken;
    private final boolean configured;

    @Autowired
    public S2RestOperationsClient(
            RestClient.Builder builder,
            @Value("${s2.rest.base-url:}") String baseUrl,
            @Value("${s2.rest.connect-timeout-ms:500}") int connectTimeoutMs,
            @Value("${s2.rest.read-timeout-ms:2000}") int readTimeoutMs,
            @Value("${s2.rest.max-attempts:3}") int maxAttempts,
            @Value("${s2.rest.service-token:}") String serviceToken,
            @Value("${s2.rest.allow-insecure-http:false}") boolean allowInsecureHttp) {
        if (connectTimeoutMs < 1 || readTimeoutMs < 1 || maxAttempts < 1 || maxAttempts > 3) {
            throw new IllegalArgumentException("S2 REST client configuration is outside safe bounds");
        }
        boolean endpointConfigured = baseUrl != null && !baseUrl.isBlank();
        String effectiveBaseUrl = endpointConfigured
                ? baseUrl : "https://s2-not-configured.invalid";
        this.serviceToken = serviceToken == null || serviceToken.isBlank() ? "" : serviceToken;
        if (!this.serviceToken.equals(this.serviceToken.trim())) {
            throw new IllegalArgumentException("S2 service token must not contain leading or trailing whitespace");
        }
        URI endpoint = URI.create(effectiveBaseUrl);
        String scheme = endpoint.getScheme();
        String host = endpoint.getHost();
        if (!endpoint.isAbsolute() || host == null || endpoint.getUserInfo() != null
                || (endpoint.getRawPath() != null && !endpoint.getRawPath().isEmpty()
                && !"/".equals(endpoint.getRawPath()))
                || endpoint.getRawQuery() != null || endpoint.getRawFragment() != null
                || (!"https".equalsIgnoreCase(scheme) && !"http".equalsIgnoreCase(scheme))) {
            throw new IllegalArgumentException("S2 REST base URL must be an absolute HTTP(S) origin without user info or query");
        }
        if (!this.serviceToken.isBlank()) {
            boolean loopbackHttp = "http".equalsIgnoreCase(scheme)
                    && ("localhost".equalsIgnoreCase(host)
                    || "127.0.0.1".equals(host)
                    || "::1".equals(host));
            boolean platformLedgerService = "http".equalsIgnoreCase(scheme)
                    && ("ledger".equalsIgnoreCase(host)
                    || "host.docker.internal".equalsIgnoreCase(host))
                    && endpoint.getPort() == 8082;
            if (!"https".equalsIgnoreCase(scheme) && !loopbackHttp
                    && !platformLedgerService && !allowInsecureHttp) {
                throw new IllegalArgumentException(
                        "S2 service credentials may only be sent over HTTPS outside loopback or ledger:8082; "
                                + "S2_REST_ALLOW_INSECURE_HTTP is development-only");
            }
        }
        HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(connectTimeoutMs))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(Duration.ofMillis(readTimeoutMs));
        this.restClient = builder.baseUrl(effectiveBaseUrl).requestFactory(requestFactory).build();
        this.maxAttempts = maxAttempts;
        this.configured = endpointConfigured && !this.serviceToken.isBlank();
    }

    public S2RestOperationsClient(RestClient.Builder builder, String baseUrl, int connectTimeoutMs,
                                  int readTimeoutMs, int maxAttempts, String serviceToken) {
        this(builder, baseUrl, connectTimeoutMs, readTimeoutMs, maxAttempts, serviceToken, false);
    }

    public S2RestOperationsClient(String baseUrl, int connectTimeoutMs, int readTimeoutMs,
                                  int maxAttempts, String serviceToken) {
        this(RestClient.builder(), baseUrl, connectTimeoutMs, readTimeoutMs, maxAttempts, serviceToken, false);
    }

    public ReleaseCommand prepareRelease(UUID transferId, UUID holdId, String reason) {
        requireIds(transferId, holdId, "Release");
        if (reason != null && (reason.isBlank() || reason.length() > 200)) {
            throw new IllegalArgumentException("S2 Release reason must contain 1 to 200 characters");
        }
        String body = reason == null ? "" : writeJson(new ReleaseRequest(reason));
        return new ReleaseCommand(transferId + ":release", transferId, holdId, body);
    }

    public CaptureCommand prepareCapture(UUID transferId, UUID holdId, boolean internal,
                                         UUID destinationAccountId, String description) {
        requireIds(transferId, holdId, "Capture");
        if (internal && destinationAccountId == null) {
            throw new IllegalArgumentException("S2 INTERNAL Capture requires destination_account_id");
        }
        if (!internal && destinationAccountId != null) {
            throw new IllegalArgumentException("S2 EXTERNAL Capture must not include destination_account_id");
        }
        if (description != null && description.length() > 300) {
            throw new IllegalArgumentException("S2 Capture description must not exceed 300 characters");
        }
        TransferType type = internal ? TransferType.INTERNAL : TransferType.EXTERNAL;
        CaptureRequest request = new CaptureRequest(type, internal ? destinationAccountId : null, description);
        return new CaptureCommand(transferId + ":capture", transferId, holdId, writeJson(request), type);
    }

    public HoldResponse getHold(UUID holdId, UUID correlationId) {
        if (holdId == null || correlationId == null) {
            throw new IllegalArgumentException("S2 Get Hold requires hold and correlation IDs");
        }
        HoldResponse response = executeGet("S2 GET hold", HOLDS_PATH + "/" + holdId,
                correlationId, HoldResponse.class);
        validateHold(response, holdId, null, true);
        return response;
    }

    public HoldResponse release(ReleaseCommand command, UUID correlationId) {
        if (command == null || command.transferId() == null || command.holdId() == null
                || command.requestBody() == null || correlationId == null) {
            throw new IllegalArgumentException("S2 Release command, hold ID and correlation ID are required");
        }
        HoldResponse response = executePost("RELEASE", "S2 POST Release",
                HOLDS_PATH + "/" + command.holdId() + "/release",
                command.idempotencyKey(), command.requestBody(), correlationId, HoldResponse.class);
        return validateReleaseResponse(response, command.transferId(), command.holdId());
    }

    public CaptureResponse capture(CaptureCommand command, UUID correlationId) {
        if (command == null || command.transferId() == null || command.holdId() == null
                || command.requestBody() == null || command.requestBody().isBlank()
                || command.transferType() == null || correlationId == null) {
            throw new IllegalArgumentException("S2 Capture command, hold ID, type and correlation ID are required");
        }
        CaptureResponse response = executePost("CAPTURE", "S2 POST Capture",
                HOLDS_PATH + "/" + command.holdId() + "/capture",
                command.idempotencyKey(), command.requestBody(), correlationId, CaptureResponse.class);
        return validateCaptureResponse(response, command.transferId(), command.holdId(),
                command.transferType(), correlationId);
    }

    public HoldResponse validateReleaseResponse(HoldResponse response, UUID expectedTransferId, UUID expectedHoldId) {
        if (expectedTransferId == null || expectedHoldId == null) {
            throw new S2RestOutcomeUnknownException("S2 Release response cannot be bound without transfer and Hold IDs");
        }
        validateHold(response, expectedHoldId, expectedTransferId, true);
        if (!"RELEASED".equals(response.status()) && !"EXPIRED".equals(response.status())) {
            throw new S2RestOutcomeUnknownException("S2 Release returned an unexpected Hold state");
        }
        return response;
    }

    /** Also binds the released Hold to the immutable source account and amount in S3. */
    public HoldResponse validateReleaseResponse(HoldResponse response, UUID expectedTransferId,
                                                UUID expectedHoldId, UUID expectedSourceAccountId,
                                                long expectedAmount) {
        validateReleaseResponse(response, expectedTransferId, expectedHoldId);
        if (expectedSourceAccountId == null || expectedAmount <= 0
                || !expectedSourceAccountId.equals(response.accountId())
                || response.amount() == null || response.amount().amount() != expectedAmount
                || !"IRR".equals(response.amount().currency())) {
            throw new S2RestOutcomeUnknownException(
                    "S2 Release response does not match the persisted source account and amount");
        }
        return response;
    }

    public CaptureResponse validateCaptureResponse(CaptureResponse response, UUID expectedTransferId,
                                                   UUID expectedHoldId, TransferType transferType,
                                                   UUID correlationId) {
        if (response == null || response.hold() == null || response.entry() == null
                || expectedTransferId == null || expectedHoldId == null
                || transferType == null || correlationId == null) {
            throw new S2RestOutcomeUnknownException(
                    "S2 Capture returned an incomplete or inconsistent Hold/JournalEntry response");
        }
        validateHold(response.hold(), expectedHoldId, expectedTransferId, true);
        if (!"CAPTURED".equals(response.hold().status())
                || response.entry().entryId() == null
                || response.entry().entryNumber() <= 0
                || response.entry().reversesEntryId() != null
                || !Boolean.FALSE.equals(response.entry().isReversed())
                || response.hold().captureEntryId() == null
                || !response.entry().entryId().equals(response.hold().captureEntryId())
                || !"TRANSFER".equals(response.entry().referenceType())
                || !expectedTransferId.equals(response.entry().referenceId())
                || response.entry().total() == null
                || response.entry().total().amount() != response.hold().amount().amount()
                || !"IRR".equals(response.entry().total().currency())
                || response.entry().postedAt() == null
                || response.entry().businessDate() == null
                || response.entry().correlationId() == null
                || !correlationId.toString().equals(response.entry().correlationId())) {
            throw new S2RestOutcomeUnknownException(
                    "S2 Capture returned an incomplete or inconsistent Hold/JournalEntry response");
        }
        String expectedType = transferType == TransferType.INTERNAL
                ? "TRANSFER_INTERNAL" : "TRANSFER_EXTERNAL";
        if (!expectedType.equals(response.entry().entryType())) {
            throw new S2RestOutcomeUnknownException("S2 Capture returned a journal entry with the wrong entry_type");
        }
        validateBalancedTransferLines(response.entry().lines(), response.entry().total().amount());
        return response;
    }

    /**
     * Binds the two journal lines to the immutable S3 transfer facts. The
     * counterparty is the destination customer account for INTERNAL transfers
     * or the configured S2 CLEARING account for EXTERNAL transfers.
     */
    public CaptureResponse validateCaptureResponse(CaptureResponse response, UUID expectedTransferId,
                                                   UUID expectedHoldId, TransferType transferType,
                                                   UUID correlationId, UUID expectedSourceAccountId,
                                                   UUID expectedCounterpartyAccountId, long expectedAmount) {
        validateCaptureResponse(response, expectedTransferId, expectedHoldId, transferType, correlationId);
        if (expectedSourceAccountId == null || expectedCounterpartyAccountId == null
                || expectedSourceAccountId.equals(expectedCounterpartyAccountId) || expectedAmount <= 0
                || !expectedSourceAccountId.equals(response.hold().accountId())
                || response.hold().amount() == null
                || response.hold().amount().amount() != expectedAmount
                || !"IRR".equals(response.hold().amount().currency())
                || response.entry().total().amount() != expectedAmount
                || !"IRR".equals(response.entry().total().currency())) {
            throw new S2RestOutcomeUnknownException(
                    "S2 Capture response does not match the persisted source account, counterparty, and amount");
        }
        JournalLineResponse debit = response.entry().lines().stream()
                .filter(line -> "DEBIT".equals(line.direction()))
                .findFirst().orElseThrow(() -> new S2RestOutcomeUnknownException(
                        "S2 Capture journal is missing its source debit line"));
        JournalLineResponse credit = response.entry().lines().stream()
                .filter(line -> "CREDIT".equals(line.direction()))
                .findFirst().orElseThrow(() -> new S2RestOutcomeUnknownException(
                        "S2 Capture journal is missing its counterparty credit line"));
        if (!expectedSourceAccountId.equals(debit.accountId())
                || !expectedCounterpartyAccountId.equals(credit.accountId())
                || debit.amount() != expectedAmount || credit.amount() != expectedAmount) {
            throw new S2RestOutcomeUnknownException(
                    "S2 Capture journal lines do not match the persisted source, counterparty, and amount");
        }
        return response;
    }

    private static void validateBalancedTransferLines(List<JournalLineResponse> lines, long expectedTotal) {
        if (lines == null || lines.size() != 2 || expectedTotal <= 0) {
            throw new S2RestOutcomeUnknownException(
                    "S2 Capture must return exactly two transfer journal lines");
        }
        JournalLineResponse debit = null;
        JournalLineResponse credit = null;
        java.util.Set<Integer> lineNumbers = new java.util.HashSet<>();
        long debitTotal = 0;
        long creditTotal = 0;
        for (JournalLineResponse line : lines) {
            if (line == null || line.lineNo() <= 0 || !lineNumbers.add(line.lineNo())
                    || line.accountId() == null || line.amount() <= 0) {
                throw new S2RestOutcomeUnknownException("S2 Capture returned an invalid journal line");
            }
            if ("DEBIT".equals(line.direction())) {
                if (debit != null) {
                    throw new S2RestOutcomeUnknownException("S2 Capture returned multiple debit lines");
                }
                debit = line;
                debitTotal = line.amount();
            } else if ("CREDIT".equals(line.direction())) {
                if (credit != null) {
                    throw new S2RestOutcomeUnknownException("S2 Capture returned multiple credit lines");
                }
                credit = line;
                creditTotal = line.amount();
            } else {
                throw new S2RestOutcomeUnknownException("S2 Capture returned an unsupported journal direction");
            }
        }
        if (debit == null || credit == null || debit.accountId().equals(credit.accountId())
                || debitTotal != expectedTotal || creditTotal != expectedTotal) {
            throw new S2RestOutcomeUnknownException(
                    "S2 Capture journal lines are not a balanced source-to-counterparty transfer");
        }
    }

    /**
     * Reads the primary-database transfer snapshot. Its JSON remains raw until
     * The provider's v3 machine-readable OpenAPI for the complete snapshot schema is still pending; until it is supplied, this adapter intentionally parses only transfer identity and state.
     */
    public JsonNode inquireTransfer(UUID transferId, UUID correlationId) {
        if (transferId == null || correlationId == null) {
            throw new IllegalArgumentException("S2 transfer inquiry requires transfer and correlation IDs");
        }
        JsonNode response = executeJsonGet("S2 GET transfer inquiry",
                TRANSFERS_INQUIRY_PATH.replace("{transferId}", transferId.toString()), correlationId);
        if (response == null || !response.isObject() || response.isEmpty()
                || !transferId.toString().equals(response.path("transfer_id").asText(null))) {
            throw new S2RestOutcomeUnknownException(
                    "S2 transfer inquiry returned an empty snapshot or a different transfer identity");
        }
        return response;
    }

    /** Parses only the identity and state needed from the provider snapshot. */
    public TransferOperationsSnapshot inquireTransferState(UUID transferId, UUID correlationId) {
        JsonNode snapshot = inquireTransfer(transferId, correlationId);
        String rawState = snapshot.path("state").asText(null);
        final TransferLedgerState state;
        try {
            state = TransferLedgerState.valueOf(rawState == null ? "" : rawState);
        } catch (IllegalArgumentException ex) {
            throw new S2RestOutcomeUnknownException("S2 transfer inquiry returned an unknown or missing ledger state", ex);
        }
        String observedAt = snapshot.path("observed_at").isTextual()
                ? snapshot.path("observed_at").asText() : null;
        return new TransferOperationsSnapshot(transferId, state, observedAt);
    }

    /**
     * Recovers the original successful response by operation and idempotency key.
     * A 404 is deliberately surfaced as inquiry-not-found, not as proof that the
     * original mutation failed or can safely be retried with a new key.
     */
    public OperationReceipt inquireOperation(Operation operation, String idempotencyKey,
                                               UUID correlationId) {
        if (operation == null || idempotencyKey == null || idempotencyKey.isBlank()
                || idempotencyKey.length() > 128 || correlationId == null) {
            throw new IllegalArgumentException("S2 operation inquiry requires operation, key and correlation ID");
        }
        final JsonNode node;
        try {
            node = executeOperationInquiry(operation, idempotencyKey, correlationId);
        } catch (S2ResourceNotFoundException ex) {
            throw new S2InquiryNotFoundException(
                    "No committed S2 receipt is visible yet; the original request may still commit", ex);
        }
        if (node == null || !node.isObject() || !"COMMITTED".equals(node.path("status").asText())
                || !node.path("http_status").isIntegralNumber()
                || !node.path("http_status").canConvertToInt()
                || !node.path("response").isObject()
                || !node.path("transfer").isObject()) {
            throw new S2RestOutcomeUnknownException("S2 operation inquiry did not return a committed receipt");
        }
        int status = node.path("http_status").asInt();
        if (status < 200 || status >= 300) {
            throw new S2RestOutcomeUnknownException("S2 operation receipt contains a non-success HTTP status");
        }
        return new OperationReceipt(status, node.path("response"), node.path("transfer"));
    }

    private JsonNode executeOperationInquiry(Operation operation, String idempotencyKey, UUID correlationId) {
        String body;
        try {
            body = executeGetBody("S2 GET operation inquiry", correlationId,
                    () -> restClient.get().uri(uriBuilder -> uriBuilder.path(OPERATIONS_INQUIRY_PATH)
                                    .queryParam("operation", operation.name())
                                    .queryParam("idempotency_key", "{key}")
                                    .build(idempotencyKey))
                            .accept(MediaType.APPLICATION_JSON)
                            .header("Authorization", "Bearer " + serviceToken)
                            .header("X-Correlation-ID", correlationId.toString())
                            .retrieve().body(String.class));
        } catch (S2ResourceNotFoundException ex) {
            throw new S2ResourceNotFoundException(
                    "S2 operation inquiry returned HTTP 404", ex);
        }
        return parseJsonBody("S2 GET operation inquiry", body);
    }

    private <T> T executePost(String operation, String destination, String path,
                              String idempotencyKey, String requestBody,
                              UUID correlationId, Class<T> responseType) {
        if (idempotencyKey == null || idempotencyKey.isBlank() || idempotencyKey.length() > 128) {
            throw new IllegalArgumentException("S2 Idempotency-Key must contain 1 to 128 characters");
        }
        requireServiceToken();
        try {
            T response = OutboundHttpRetry.execute(destination, correlationId.toString(), maxAttempts, () -> {
                RestClient.RequestBodySpec request = restClient.post().uri(path)
                        .contentType(MediaType.APPLICATION_JSON)
                        .accept(MediaType.APPLICATION_JSON)
                        .header("Authorization", "Bearer " + serviceToken)
                        .header("Idempotency-Key", idempotencyKey)
                        .header("X-Correlation-ID", correlationId.toString());
                if (requestBody != null && !requestBody.isEmpty()) request.body(requestBody);
                return request.retrieve().body(responseType);
            });
            if (response == null) throw new S2RestOutcomeUnknownException(destination + " returned an empty response");
            return response;
        } catch (RestClientResponseException ex) {
            throw mapMutationFailure(operation, ex);
        } catch (RestClientException ex) {
            throw new S2RestOutcomeUnknownException(destination + " outcome is unknown after HTTP transport failure", ex);
        }
    }

    private <T> T executeGet(String destination, String path, UUID correlationId, Class<T> responseType) {
        requireServiceToken();
        try {
            return OutboundHttpRetry.execute(destination, correlationId.toString(), maxAttempts,
                    () -> restClient.get().uri(path)
                            .accept(MediaType.APPLICATION_JSON)
                            .header("Authorization", "Bearer " + serviceToken)
                            .header("X-Correlation-ID", correlationId.toString())
                            .retrieve().body(responseType));
        } catch (RestClientResponseException ex) {
            int status = ex.getStatusCode().value();
            if (status == 401 || status == 403) throw new S2RestAuthenticationException(status, ex);
            if (status == 404) throw new S2ResourceNotFoundException(destination + " returned HTTP 404", ex);
            throw new S2RestOutcomeUnknownException(destination + " could not be confirmed (HTTP " + status + ")", ex);
        } catch (RestClientException ex) {
            throw new S2RestOutcomeUnknownException(destination + " outcome is unknown after HTTP transport failure", ex);
        }
    }

    /**
     * Reads an untyped provider JSON document as text and parses it with the
     * application's Jackson 2 wire mapper. Spring Boot 4's RestClient may use
     * Jackson 3 converters, whose JsonNode type is not compatible with the
     * Jackson 2 JsonNode used by this adapter and its domain-level receipt.
     */
    private JsonNode executeJsonGet(String destination, String path, UUID correlationId) {
        String body = executeGetBody(destination, correlationId,
                () -> restClient.get().uri(path)
                        .accept(MediaType.APPLICATION_JSON)
                        .header("Authorization", "Bearer " + serviceToken)
                        .header("X-Correlation-ID", correlationId.toString())
                        .retrieve().body(String.class));
        return parseJsonBody(destination, body);
    }

    private String executeGetBody(String destination, UUID correlationId,
                                  java.util.function.Supplier<String> request) {
        requireServiceToken();
        try {
            return OutboundHttpRetry.execute(destination, correlationId.toString(), maxAttempts, request);
        } catch (RestClientResponseException ex) {
            int status = ex.getStatusCode().value();
            if (status == 401 || status == 403) throw new S2RestAuthenticationException(status, ex);
            if (status == 404) throw new S2ResourceNotFoundException(destination + " returned HTTP 404", ex);
            throw new S2RestOutcomeUnknownException(destination + " could not be confirmed (HTTP " + status + ")", ex);
        } catch (RestClientException ex) {
            throw new S2RestOutcomeUnknownException(destination + " outcome is unknown after HTTP transport failure", ex);
        }
    }

    private static JsonNode parseJsonBody(String destination, String body) {
        if (body == null || body.isBlank()) {
            throw new S2RestOutcomeUnknownException(destination + " returned an empty JSON response");
        }
        try {
            JsonNode parsed = WIRE_MAPPER.readTree(body);
            if (parsed == null) {
                throw new S2RestOutcomeUnknownException(destination + " returned an empty JSON response");
            }
            return parsed;
        } catch (JsonProcessingException ex) {
            throw new S2RestOutcomeUnknownException(destination + " returned malformed JSON", ex);
        }
    }

    private RuntimeException mapMutationFailure(String operation, RestClientResponseException ex) {
        int status = ex.getStatusCode().value();
        if (status == 401 || status == 403) return new S2RestAuthenticationException(status, ex);
        String code = problemCode(ex);
        if (isDefinitiveNoEffect(operation, status, code)) {
            return new S2RestMutationRejectedException(status, code, ex);
        }
        return new S2RestOutcomeUnknownException(
                "S2 " + operation + " outcome is unknown after HTTP " + status + " code=" + safeCode(code), ex);
    }

    private static boolean isDefinitiveNoEffect(String operation, int status, String code) {
        if (status == 422) {
            // v2 explicitly guarantees no effect for a blocked-account Capture.
            return "CAPTURE".equals(operation) && "ACCOUNT_BLOCKED".equals(code);
        }
        if (status != 409) return false;
        return switch (operation) {
            case "RELEASE" -> "HOLD_ALREADY_CAPTURED".equals(code);
            // The v2 handoff does not pin down Capture's expiry/conflict codes.
            default -> false;
        };
    }

    private static String problemCode(RestClientResponseException ex) {
        try {
            JsonNode body = WIRE_MAPPER.readTree(ex.getResponseBodyAsString());
            return body == null ? null : body.path("code").asText(null);
        } catch (JsonProcessingException ignored) {
            return null;
        }
    }

    private static String writeJson(Object value) {
        try {
            return WIRE_MAPPER.writeValueAsString(value);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Could not serialize S2 request body", ex);
        }
    }

    private void requireServiceToken() {
        if (!configured) {
            throw new S2RestAuthenticationException(503,
                    new IllegalStateException("S2 REST endpoint or service token is not configured"));
        }
    }

    private static void validateHold(HoldResponse response, UUID expectedHoldId,
                                    UUID expectedTransferId, boolean allowResolved) {
        if (response == null || response.holdId() == null || response.accountId() == null
                || response.amount() == null || response.amount().amount() <= 0
                || !"IRR".equals(response.amount().currency()) || response.status() == null
                || response.transferId() == null || response.expiresAt() == null || response.createdAt() == null
                || !expectedHoldId.equals(response.holdId())
                || (expectedTransferId != null && !expectedTransferId.equals(response.transferId()))) {
            throw new S2RestOutcomeUnknownException("S2 returned an incomplete or inconsistent Hold response");
        }
        if (allowResolved) {
            if (!List.of("ACTIVE", "RELEASED", "EXPIRED", "CAPTURED").contains(response.status())) {
                throw new S2RestOutcomeUnknownException("S2 returned an unexpected Hold state");
            }
        } else if (!"ACTIVE".equals(response.status())) {
            throw new S2RestOutcomeUnknownException("S2 returned an unexpected Hold state");
        }
    }

    private static void requireIds(UUID transferId, UUID resourceId, String operation) {
        if (transferId == null || resourceId == null) {
            throw new IllegalArgumentException("S2 " + operation + " requires transfer and resource IDs");
        }
    }

    public enum Operation { HOLD, CAPTURE, RELEASE }
    public enum TransferLedgerState { ACTIVE, RELEASED, EXPIRED, CAPTURED, REVERSED }
    public enum TransferType { INTERNAL, EXTERNAL }

    public record TransferOperationsSnapshot(UUID transferId, TransferLedgerState state, String observedAt) { }

    public record ReleaseCommand(String idempotencyKey, UUID transferId, UUID holdId, String requestBody) { }
    public record CaptureCommand(String idempotencyKey, UUID transferId, UUID holdId,
                                 String requestBody, TransferType transferType) { }
    public record ReleaseRequest(@JsonProperty("reason") String reason) { }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record CaptureRequest(
            @JsonProperty("transfer_type") TransferType transferType,
            @JsonProperty("destination_account_id") UUID destinationAccountId,
            @JsonProperty("description") String description) { }

    public record Money(@JsonProperty("amount") long amount,
                        @JsonProperty("currency") String currency) { }

    public record HoldResponse(
            @JsonProperty("hold_id") UUID holdId,
            @JsonProperty("account_id") UUID accountId,
            @JsonProperty("amount") Money amount,
            @JsonProperty("status") String status,
            @JsonProperty("transfer_id") UUID transferId,
            @JsonProperty("expires_at") OffsetDateTime expiresAt,
            @JsonProperty("capture_entry_id") UUID captureEntryId,
            @JsonProperty("created_at") OffsetDateTime createdAt,
            @JsonProperty("resolved_at") OffsetDateTime resolvedAt) { }

    public record CaptureResponse(
            @JsonProperty("hold") HoldResponse hold,
            @JsonProperty("entry") JournalEntryResponse entry) { }

    public record JournalLineResponse(
            @JsonProperty("line_no") int lineNo,
            @JsonProperty("account_id") UUID accountId,
            @JsonProperty("direction") String direction,
            @JsonProperty("amount") long amount,
            @JsonProperty("balance_after") long balanceAfter) { }

    public record JournalEntryResponse(
            @JsonProperty("entry_id") UUID entryId,
            @JsonProperty("entry_number") long entryNumber,
            @JsonProperty("entry_type") String entryType,
            @JsonProperty("reference_type") String referenceType,
            @JsonProperty("reference_id") UUID referenceId,
            @JsonProperty("description") String description,
            @JsonProperty("total") Money total,
            @JsonProperty("posted_at") OffsetDateTime postedAt,
            @JsonProperty("business_date") LocalDate businessDate,
            @JsonProperty("reverses_entry_id") UUID reversesEntryId,
            @JsonProperty("is_reversed") Boolean isReversed,
            @JsonProperty("correlation_id") String correlationId,
            @JsonProperty("lines") List<JournalLineResponse> lines) { }

    public record OperationReceipt(int httpStatus, JsonNode response, JsonNode transfer) { }

    public static class S2RestAuthenticationException extends RuntimeException {
        private final int httpStatus;
        public S2RestAuthenticationException(int httpStatus, Throwable cause) {
            super("S2 service authentication failed with HTTP " + httpStatus, cause);
            this.httpStatus = httpStatus;
        }
        public int httpStatus() { return httpStatus; }
    }

    public static class S2RestMutationRejectedException extends RuntimeException {
        private final int httpStatus;
        private final String code;
        public S2RestMutationRejectedException(int httpStatus, String code, Throwable cause) {
            super("S2 rejected the mutation with HTTP " + httpStatus + " code=" + safeCode(code), cause);
            this.httpStatus = httpStatus;
            this.code = safeCode(code);
        }
        public int httpStatus() { return httpStatus; }
        public String code() { return code; }
    }

    public static class S2RestOutcomeUnknownException extends RuntimeException {
        public S2RestOutcomeUnknownException(String message) { super(message); }
        public S2RestOutcomeUnknownException(String message, Throwable cause) { super(message, cause); }
    }

    public static class S2ResourceNotFoundException extends RuntimeException {
        public S2ResourceNotFoundException(String message, Throwable cause) { super(message, cause); }
    }

    public static class S2InquiryNotFoundException extends RuntimeException {
        public S2InquiryNotFoundException(String message, Throwable cause) { super(message, cause); }
    }

    private static String safeCode(String code) {
        return code == null || !code.matches("[A-Z0-9_]{1,64}") ? "UNKNOWN" : code;
    }
}
