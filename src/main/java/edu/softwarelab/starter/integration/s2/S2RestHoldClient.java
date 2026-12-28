package edu.softwarelab.starter.integration.s2;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.net.URI;
import java.net.http.HttpClient;
import java.util.UUID;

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

/** S2 v2 REST adapter for creating a durable funds Hold. */
@Component
public class S2RestHoldClient {
    public static final String HOLD_PATH = "/api/v1/holds";
    private static final String CURRENCY_IRR = "IRR";
    private static final ObjectMapper ERROR_BODY_MAPPER = new ObjectMapper();

    private final RestClient restClient;
    private final int maxAttempts;
    private final long holdTtlSeconds;
    private final String serviceToken;
    private final boolean configured;

    @Autowired
    public S2RestHoldClient(
            RestClient.Builder builder,
            @Value("${s2.rest.base-url:}") String baseUrl,
            @Value("${s2.rest.connect-timeout-ms:500}") int connectTimeoutMs,
            @Value("${s2.rest.read-timeout-ms:2000}") int readTimeoutMs,
            @Value("${s2.rest.max-attempts:3}") int maxAttempts,
            @Value("${s2.rest.hold-ttl-seconds:10800}") long holdTtlSeconds,
            @Value("${s2.rest.service-token:}") String serviceToken,
            @Value("${s2.rest.allow-insecure-http:false}") boolean allowInsecureHttp) {
        if (connectTimeoutMs < 1 || readTimeoutMs < 1
                || maxAttempts < 1 || maxAttempts > 3
                || holdTtlSeconds < 1) {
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
        this.holdTtlSeconds = holdTtlSeconds;
    }

    public S2RestHoldClient(RestClient.Builder builder, String baseUrl, int connectTimeoutMs,
                            int readTimeoutMs, int maxAttempts, long holdTtlSeconds, String serviceToken) {
        this(builder, baseUrl, connectTimeoutMs, readTimeoutMs,
                maxAttempts, holdTtlSeconds, serviceToken, false);
    }

    public S2RestHoldClient(String baseUrl, int connectTimeoutMs, int readTimeoutMs,
                            int maxAttempts, long holdTtlSeconds, String serviceToken) {
        this(RestClient.builder(), baseUrl, connectTimeoutMs, readTimeoutMs,
                maxAttempts, holdTtlSeconds, serviceToken, false);
    }

    /** Backward-compatible convenience method for adapter-level tests. */
    public HoldResponse createHold(UUID sourceAccountId, long amount,
                                   String currency, UUID transferId, UUID correlationId) {
        return createHold(prepareHold(sourceAccountId, amount, currency, transferId), correlationId);
    }

    /** Creates the deterministic wire request that must be persisted before dispatch. */
    public HoldCommand prepareHold(UUID sourceAccountId, long amount,
                                   String currency, UUID transferId) {
        if (sourceAccountId == null || transferId == null) {
            throw new IllegalArgumentException("S2 Hold requires source account and transfer IDs");
        }
        if (amount <= 0 || !CURRENCY_IRR.equals(currency)) {
            throw new IllegalArgumentException("S2 Hold amount must be positive and currency must be IRR");
        }
        String key = transferId + ":hold";
        String body = "{\"account_id\":\"" + sourceAccountId
                + "\",\"amount\":{\"amount\":" + amount
                + ",\"currency\":\"IRR\"},\"transfer_id\":\"" + transferId
                + "\",\"expires_in_seconds\":" + holdTtlSeconds + "}";
        return new HoldCommand(key, body, amount, sourceAccountId, transferId);
    }

    /**
     * Sends the previously persisted request unchanged. Every retry preserves
     * the same idempotency key and exact request body.
     */
    public HoldResponse createHold(HoldCommand command, UUID correlationId) {
        HoldRequest requestedHold = validateCommand(command, correlationId);
        if (!configured) {
            throw new S2HoldAuthenticationException(503,
                    new IllegalStateException("S2 REST endpoint or service token is not configured"));
        }

        final HoldResponse response;
        try {
            response = OutboundHttpRetry.execute(
                    "S2 POST " + HOLD_PATH, correlationId.toString(), maxAttempts,
                    () -> restClient.post()
                            .uri(HOLD_PATH)
                            .contentType(MediaType.APPLICATION_JSON)
                            .accept(MediaType.APPLICATION_JSON)
                            .header("Authorization", "Bearer " + serviceToken)
                            .header("Idempotency-Key", command.idempotencyKey())
                            .header("X-Correlation-ID", correlationId.toString())
                            .body(command.requestBody())
                            .retrieve()
                            .body(HoldResponse.class));
        } catch (RestClientResponseException ex) {
            int status = ex.getStatusCode().value();
            if (status == 401 || status == 403) {
                throw new S2HoldAuthenticationException(status, ex);
            }
            if (status == 408 || status == 429 || status >= 500) {
                throw new S2HoldOutcomeUnknownException(
                        "S2 Hold outcome is unknown after HTTP " + status, ex);
            }
            if (isDefinitiveInsufficientFunds(ex)) {
                throw new S2HoldRejectedException(status, ex);
            }
            throw new S2HoldOutcomeUnknownException(
                    "S2 Hold outcome is ambiguous after HTTP " + status, ex);
        } catch (RestClientException ex) {
            throw new S2HoldOutcomeUnknownException(
                    "S2 Hold outcome is unknown after an HTTP transport/response failure", ex);
        }

        if (response == null || response.holdId() == null
                || response.accountId() == null
                || !command.sourceAccountId().equals(response.accountId())
                || response.transferId() == null
                || !command.transferId().equals(response.transferId())
                || !"ACTIVE".equals(response.status())
                || response.amount() == null
                || response.amount().amount() != command.amount()
                || !CURRENCY_IRR.equals(response.amount().currency())
                || response.expiresAt() == null
                || response.createdAt() == null
                || !response.expiresAt().isAfter(response.createdAt())) {
            throw new S2HoldOutcomeUnknownException(
                    "S2 returned an incomplete or inconsistent Hold response");
        }
        long actualTtlSeconds = Duration.between(response.createdAt(), response.expiresAt()).getSeconds();
        long minimumAcceptedTtlSeconds = Math.max(1L, requestedHold.expiresInSeconds() - 5L);
        if (actualTtlSeconds < minimumAcceptedTtlSeconds) {
            throw new S2HoldOutcomeUnknownException(
                    "S2 Hold expires earlier than the persisted expires_in_seconds request");
        }
        return response;
    }

    private static HoldRequest validateCommand(HoldCommand command, UUID correlationId) {
        if (command == null || correlationId == null
                || command.idempotencyKey() == null || command.idempotencyKey().isBlank()
                || command.idempotencyKey().length() > 128
                || command.requestBody() == null || command.requestBody().isBlank()
                || command.amount() <= 0
                || command.sourceAccountId() == null || command.transferId() == null) {
            throw new IllegalArgumentException("S2 Hold command identity, body, amount and correlation ID are required");
        }

        final HoldRequest request;
        try {
            request = ERROR_BODY_MAPPER.readValue(command.requestBody(), HoldRequest.class);
        } catch (JsonProcessingException ex) {
            throw new IllegalArgumentException("Persisted S2 Hold request body is not valid JSON", ex);
        }
        if (request == null || !command.sourceAccountId().equals(request.accountId())
                || !command.transferId().equals(request.transferId())
                || request.amount() == null || request.amount().amount() != command.amount()
                || !CURRENCY_IRR.equals(request.amount().currency())
                || request.expiresInSeconds() < 1) {
            throw new IllegalArgumentException(
                    "Persisted S2 Hold request body does not match its immutable command identity");
        }
        return request;
    }

    private static boolean isDefinitiveInsufficientFunds(RestClientResponseException ex) {
        if (ex.getStatusCode().value() != 422) return false;
        try {
            JsonNode problem = ERROR_BODY_MAPPER.readTree(ex.getResponseBodyAsString());
            return problem != null && "INSUFFICIENT_FUNDS".equals(problem.path("code").asText());
        } catch (JsonProcessingException ignored) {
            return false;
        }
    }

    public record HoldCommand(String idempotencyKey, String requestBody, long amount,
                              UUID sourceAccountId, UUID transferId) { }

    public record HoldRequest(
            @JsonProperty("account_id") UUID accountId,
            @JsonProperty("amount") Money amount,
            @JsonProperty("transfer_id") UUID transferId,
            @JsonProperty("expires_in_seconds") long expiresInSeconds) { }

    public record Money(
            @JsonProperty("amount") long amount,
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

    public static class S2HoldRejectedException extends RuntimeException {
        private final int httpStatus;
        public S2HoldRejectedException(int httpStatus, Throwable cause) {
            super("S2 rejected the Hold request with HTTP " + httpStatus, cause);
            this.httpStatus = httpStatus;
        }
        public int httpStatus() { return httpStatus; }
    }

    public static class S2HoldAuthenticationException extends RuntimeException {
        private final int httpStatus;
        public S2HoldAuthenticationException(int httpStatus, Throwable cause) {
            super("S2 service authentication failed with HTTP " + httpStatus, cause);
            this.httpStatus = httpStatus;
        }
        public int httpStatus() { return httpStatus; }
    }

    public static class S2HoldOutcomeUnknownException extends RuntimeException {
        public S2HoldOutcomeUnknownException(String message) { super(message); }
        public S2HoldOutcomeUnknownException(String message, Throwable cause) { super(message, cause); }
    }
}
