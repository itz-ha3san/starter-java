package edu.softwarelab.starter.integration.s4;

import java.time.Instant;
import java.net.URI;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.List;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import edu.softwarelab.starter.integration.OutboundHttpRetry;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

/**
 * HTTP client for the S4-RSK First-Contract (OpenAPI 1.1.0).
 *
 * <p>S4 requires its own active service account in the {@code payment_service}
 * group. This credential is deliberately separate from customer JWTs and S3's
 * separate service secret. Access tokens are short-lived (five minutes); refresh
 * tokens rotate on every use and are replaced atomically in memory.
 */
@Component
public class S4RiskAssessmentClient {
    private static final Logger log = LoggerFactory.getLogger(S4RiskAssessmentClient.class);

    private static final String TOKEN_PATH = "/api/v1/auth/token/";
    private static final String REFRESH_PATH = "/api/v1/auth/token/refresh/";
    private static final String ASSESS_PATH = "/api/v1/risk-assessments";
    private static final String SERVICE_KEY_HEADER = "X-Service-Key";
    public static final String OUTBOX_TOPIC = "http.s4.risk-assessments";
    private static final long ACCESS_TOKEN_LIFETIME_SECONDS = 270L;

    private final RestClient restClient;
    private final String username;
    private final String password;
    private final String serviceKey;
    private final int maxAttempts;
    private final boolean configured;

    private String accessToken;
    private String refreshToken;
    private Instant accessExpiresAt = Instant.EPOCH;

    public S4RiskAssessmentClient(RestClient.Builder builder, String baseUrl,
                                  String username, String password) {
        this(builder, baseUrl, username, password, 500, 2_000, 3, false, "");
    }

    /** Compatibility constructor for tests and explicitly configured local callers. */
    public S4RiskAssessmentClient(RestClient.Builder builder, String baseUrl,
                                  String username, String password,
                                  int connectTimeoutMs, int readTimeoutMs, int maxAttempts) {
        this(builder, baseUrl, username, password,
                connectTimeoutMs, readTimeoutMs, maxAttempts, false, "");
    }

    /** Compatibility constructor for callers without an S4 X-Service-Key header. */
    public S4RiskAssessmentClient(RestClient.Builder builder, String baseUrl,
                                  String username, String password,
                                  int connectTimeoutMs, int readTimeoutMs, int maxAttempts,
                                  boolean allowInsecureHttp) {
        this(builder, baseUrl, username, password,
                connectTimeoutMs, readTimeoutMs, maxAttempts, allowInsecureHttp, "");
    }

    @Autowired
    public S4RiskAssessmentClient(
            RestClient.Builder builder,
            @Value("${s4.rsk.base-url:}") String baseUrl,
            @Value("${s4.rsk.username:}") String username,
            @Value("${s4.rsk.password:}") String password,
            @Value("${s4.rsk.connect-timeout-ms:500}") int connectTimeoutMs,
            @Value("${s4.rsk.read-timeout-ms:2000}") int readTimeoutMs,
            @Value("${s4.rsk.max-attempts:3}") int maxAttempts,
            @Value("${s4.rsk.allow-insecure-http:false}") boolean allowInsecureHttp,
            @Value("${s4.rsk.service-key:}") String serviceKey) {
        if (connectTimeoutMs < 1 || readTimeoutMs < 1 || maxAttempts < 1 || maxAttempts > 3) {
            throw new IllegalArgumentException("S4 HTTP timeout/retry settings are outside safe bounds");
        }
        boolean endpointConfigured = baseUrl != null && !baseUrl.isBlank();
        URI endpoint = endpointConfigured
                ? validateBaseUri(baseUrl, allowInsecureHttp)
                : URI.create("https://s4-not-configured.invalid");
        log.info("s4_risk_endpoint scheme={} host={} port={}",
                endpoint.getScheme(), endpoint.getHost(),
                endpoint.getPort() < 0 ? ("https".equalsIgnoreCase(endpoint.getScheme()) ? 443 : 80) : endpoint.getPort());
        // Use a buffered HTTP/1.1 request factory so requests carry an explicit
        // Content-Length header instead of Transfer-Encoding: chunked (Django S4
        // rejects chunked request bodies as empty). Redirects are disabled so a
        // service Bearer token is never forwarded to another origin.
        org.springframework.http.client.SimpleClientHttpRequestFactory requestFactory =
                new org.springframework.http.client.SimpleClientHttpRequestFactory() {
                    @Override
                    protected void prepareConnection(java.net.HttpURLConnection connection, String httpMethod)
                            throws java.io.IOException {
                        super.prepareConnection(connection, httpMethod);
                        connection.setInstanceFollowRedirects(false);
                    }
                };
        requestFactory.setConnectTimeout(Duration.ofMillis(connectTimeoutMs));
        requestFactory.setReadTimeout(Duration.ofMillis(readTimeoutMs));
        this.restClient = builder
                .requestFactory(new org.springframework.http.client.BufferingClientHttpRequestFactory(requestFactory))
                .baseUrl(endpoint.toString())
                .build();
        this.username = username == null ? "" : username;
        this.password = password == null ? "" : password;
        this.serviceKey = serviceKey == null ? "" : serviceKey.trim();
        this.maxAttempts = maxAttempts;
        this.configured = endpointConfigured
                && !this.username.isBlank() && !this.password.isBlank();
        if (!this.configured) {
            log.warn("s4_risk_client state=disabled reason=configuration_missing");
        }
    }

    private static URI validateBaseUri(String baseUrl, boolean allowInsecureHttp) {
        final URI uri;
        try {
            uri = URI.create(baseUrl);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("S4 base URL is invalid", ex);
        }
        String scheme = uri.getScheme();
        String host = uri.getHost();
        if (!uri.isAbsolute() || host == null || uri.getUserInfo() != null
                || uri.getQuery() != null || uri.getFragment() != null
                || !("https".equalsIgnoreCase(scheme) || "http".equalsIgnoreCase(scheme))) {
            throw new IllegalArgumentException(
                    "S4 base URL must be an absolute HTTP(S) origin without credentials or query");
        }
        boolean loopback = "localhost".equalsIgnoreCase(host)
                || "127.0.0.1".equals(host) || "::1".equals(host);
        boolean platformRiskService = "risk".equalsIgnoreCase(host)
                && uri.getPort() == 8084;
        boolean platformHostGateway = "host.docker.internal".equalsIgnoreCase(host)
                && uri.getPort() == 8084;
        if (!"https".equalsIgnoreCase(scheme) && !loopback
                && !platformRiskService && !platformHostGateway && !allowInsecureHttp) {
            throw new IllegalArgumentException(
                    "S4 must use HTTPS outside loopback or the isolated risk:8084 endpoint; "
                            + "S4_RSK_ALLOW_INSECURE_HTTP is development-only");
        }
        return uri;
    }

    public boolean isConfigured() {
        return configured;
    }

    private void ensureConfigured() {
        if (!configured) {
            throw new S4ConfigurationException("S4 risk assessment is not configured");
        }
    }

    /** Create an assessment; the same idempotency key must be reused on retries. */
    public RiskAssessment assess(RiskAssessmentRequest request, UUID idempotencyKey,
                                 String correlationId) {
        if (request == null || request.transaction_id() == null) {
            throw new IllegalArgumentException("S4 risk assessment request and transaction_id are required");
        }
        if (idempotencyKey == null) {
            throw new IllegalArgumentException("S4 Idempotency-Key UUID is required");
        }
        ensureConfigured();

        for (int authAttempt = 0; authAttempt < 2; authAttempt++) {
            String token = accessToken(correlationId);
            try {
                return OutboundHttpRetry.execute("S4 POST " + ASSESS_PATH, correlationId,
                        maxAttempts, () -> {
                            RiskAssessment response = restClient.post()
                                    .uri(ASSESS_PATH)
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .accept(MediaType.APPLICATION_JSON)
                                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                                    .header("Idempotency-Key", idempotencyKey.toString())
                                    .headers(headers -> {
                                        setServiceKey(headers, serviceKey);
                                        setCorrelation(headers, correlationId);
                                    })
                                    .body(request)
                                    .retrieve()
                                    .body(RiskAssessment.class);
                            if (response == null || response.decisionId() == null
                                    || response.transactionId() == null || response.decision() == null) {
                                throw new S4UnavailableException("S4 returned an incomplete risk assessment");
                            }
                            return response;
                        });
            } catch (RestClientResponseException ex) {
                if (ex.getStatusCode().value() == 401 && authAttempt == 0) {
                    refreshAfterUnauthorized(token, correlationId);
                    continue;
                }
                throw mapFailure(ex);
            } catch (RestClientException ex) {
                throw mapFailure(ex);
            }
        }
        throw new S4AuthenticationException("S4 rejected the service token after refresh");
    }

    /** Read the immutable initial assessment. Manual decisions arrive by callback, not polling. */
    public RiskAssessment getAssessment(UUID decisionId, String correlationId) {
        if (decisionId == null) {
            throw new IllegalArgumentException("decision_id is required");
        }
        ensureConfigured();
        for (int authAttempt = 0; authAttempt < 2; authAttempt++) {
            String token = accessToken(correlationId);
            try {
                return OutboundHttpRetry.execute("S4 GET " + ASSESS_PATH + "/{decisionId}",
                        correlationId, maxAttempts, () -> {
                            ResponseEntity<RiskAssessment> response = restClient.get()
                                    .uri(ASSESS_PATH + "/{decisionId}", decisionId)
                                    .accept(MediaType.APPLICATION_JSON)
                                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                                    .headers(headers -> {
                                        setServiceKey(headers, serviceKey);
                                        setCorrelation(headers, correlationId);
                                    })
                                    .retrieve()
                                    .toEntity(RiskAssessment.class);
                            if (response == null || !response.getStatusCode().is2xxSuccessful()
                                    || response.getBody() == null) {
                                throw new S4UnavailableException(
                                        "S4 assessment lookup returned a redirect or incomplete response");
                            }
                            return response.getBody();
                        });
            } catch (RestClientResponseException ex) {
                if (ex.getStatusCode().value() == 401 && authAttempt == 0) {
                    refreshAfterUnauthorized(token, correlationId);
                    continue;
                }
                throw mapFailure(ex);
            } catch (RestClientException ex) {
                throw mapFailure(ex);
            }
        }
        throw new S4AuthenticationException("S4 rejected the service token after refresh");
    }

    private synchronized String accessToken(String correlationId) {
        if (accessToken != null && Instant.now().isBefore(accessExpiresAt.minusSeconds(15))) {
            return accessToken;
        }
        if (refreshToken != null) {
            try {
                rotateRefreshToken(correlationId);
                return accessToken;
            } catch (RestClientException ex) {
                if (!(ex instanceof RestClientResponseException response)
                        || (response.getStatusCode().value() != 400 && response.getStatusCode().value() != 401)) {
                    throw mapFailure(ex);
                }
                // A revoked/expired refresh token is not reused. Re-authenticate
                // with the service credentials; never log either token.
                clearTokens();
            }
        }
        obtainToken(correlationId);
        return accessToken;
    }

    private synchronized void refreshAfterUnauthorized(String rejectedAccessToken, String correlationId) {
        // Another request may already have rotated the token while this request
        // was in flight. Do not rotate a refresh token twice unnecessarily.
        if (accessToken != null && !accessToken.equals(rejectedAccessToken)
                && Instant.now().isBefore(accessExpiresAt)) {
            return;
        }
        if (refreshToken != null) {
            try {
                rotateRefreshToken(correlationId);
                return;
            } catch (RestClientException ex) {
                if (!(ex instanceof RestClientResponseException response)
                        || (response.getStatusCode().value() != 400 && response.getStatusCode().value() != 401)) {
                    throw mapFailure(ex);
                }
                clearTokens();
            }
        }
        obtainToken(correlationId);
    }

    private void obtainToken(String correlationId) {
        if (username == null || username.isBlank() || password == null || password.isBlank()) {
            throw new S4ConfigurationException(
                    "S4 service-account credentials (S4_RSK_USERNAME/S4_RSK_PASSWORD) are required");
        }
        try {
            TokenPair pair = restClient.post()
                    .uri(TOKEN_PATH)
                    .contentType(MediaType.APPLICATION_JSON)
                    .accept(MediaType.APPLICATION_JSON)
                    .headers(headers -> setCorrelation(headers, correlationId))
                    .body(new LoginRequest(username, password))
                    .retrieve()
                    .body(TokenPair.class);
            store(pair);
            log.info("upstream_request destination=S4:{} attempt=1 result=success retryable=false correlation_id={}",
                    TOKEN_PATH, safeCorrelation(correlationId));
        } catch (RestClientException ex) {
            logTokenFailure(TOKEN_PATH, ex, correlationId);
            throw mapFailure(ex);
        } catch (RuntimeException ex) {
            log.warn("upstream_request destination=S4:{} attempt=1 result=invalid_response retryable=false correlation_id={}",
                    TOKEN_PATH, safeCorrelation(correlationId));
            throw ex;
        }
    }

    private void rotateRefreshToken(String correlationId) {
        if (refreshToken == null || refreshToken.isBlank()) {
            throw new S4AuthenticationException("S4 refresh token is unavailable");
        }
        try {
            TokenPair pair = restClient.post()
                    .uri(REFRESH_PATH)
                    .contentType(MediaType.APPLICATION_JSON)
                    .accept(MediaType.APPLICATION_JSON)
                    .headers(headers -> setCorrelation(headers, correlationId))
                    .body(new RefreshRequest(refreshToken))
                    .retrieve()
                    .body(TokenPair.class);
            // S4 rotates refresh on every successful call. Store both returned
            // values together, replacing the old refresh token immediately.
            store(pair);
            log.info("upstream_request destination=S4:{} attempt=1 result=success retryable=false correlation_id={}",
                    REFRESH_PATH, safeCorrelation(correlationId));
        } catch (RestClientException ex) {
            logTokenFailure(REFRESH_PATH, ex, correlationId);
            throw ex;
        } catch (RuntimeException ex) {
            log.warn("upstream_request destination=S4:{} attempt=1 result=invalid_response retryable=false correlation_id={}",
                    REFRESH_PATH, safeCorrelation(correlationId));
            throw ex;
        }
    }

    private void logTokenFailure(String path, RestClientException ex, String correlationId) {
        int status = ex instanceof RestClientResponseException response
                ? response.getStatusCode().value() : 0;
        String result = status == 0
                ? (OutboundHttpRetry.isTimeout(ex) ? "timeout" : "transport_error")
                : "http_error";
        log.warn("upstream_request destination=S4:{} attempt=1 result={} status={} retryable=false correlation_id={}",
                path, result, status == 0 ? "-" : status, safeCorrelation(correlationId));
    }

    private static String safeCorrelation(String value) {
        return value == null || value.isBlank() ? "-" : value;
    }

    private void store(TokenPair pair) {
        if (pair == null || blank(pair.access()) || blank(pair.refresh())) {
            clearTokens();
            throw new S4UnavailableException("S4 token endpoint returned an incomplete token pair");
        }
        accessToken = pair.access();
        refreshToken = pair.refresh();
        accessExpiresAt = Instant.now().plusSeconds(ACCESS_TOKEN_LIFETIME_SECONDS);
    }

    private void clearTokens() {
        accessToken = null;
        refreshToken = null;
        accessExpiresAt = Instant.EPOCH;
    }

    private RuntimeException mapFailure(RestClientException ex) {
        if (ex instanceof RestClientResponseException response) {
            int status = response.getStatusCode().value();
            if (status == 401) return new S4AuthenticationException("S4 rejected the service credentials/token", ex);
            if (status == 403) return new S4ForbiddenException("S4 service account lacks payment_service permission", ex);
            if (status == 409) return new S4ConflictException("S4 rejected an idempotency-key reuse", ex);
            if (status == 400) return new S4RequestRejectedException("S4 rejected the risk assessment request", ex);
            if (status == 404) return new S4NotFoundException("S4 risk assessment was not found", ex);
            if (status == 504) return new S4TimeoutException("S4 request exceeded its configured deadline", ex);
            return new S4UnavailableException("S4 returned HTTP " + status, ex);
        }
        if (OutboundHttpRetry.isTimeout(ex)) {
            return new S4TimeoutException("S4 request exceeded its configured deadline", ex);
        }
        return new S4UnavailableException("S4 risk assessment request failed", ex);
    }

    private static void setServiceKey(HttpHeaders headers, String serviceKey) {
        if (serviceKey != null && !serviceKey.isBlank()) {
            headers.set(SERVICE_KEY_HEADER, serviceKey);
        }
    }

    private static void setCorrelation(HttpHeaders headers, String correlationId) {
        if (correlationId != null && !correlationId.isBlank()) {
            headers.set("X-Correlation-ID", correlationId);
        }
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    public record LoginRequest(String username, String password) { }
    public record RefreshRequest(String refresh) { }
    public record TokenPair(String access, String refresh) { }

    public record RiskAssessmentRequest(
            UUID transaction_id,
            String transfer_type,
            UUID source_account_id,
            UUID destination_account_id,
            String destination_iban,
            long amount,
            String currency,
            OffsetDateTime occurred_at) {

        public RiskAssessmentRequest {
            if (transaction_id == null || source_account_id == null || amount <= 0
                    || !"IRR".equals(currency) || occurred_at == null) {
                throw new IllegalArgumentException("S4 risk request has missing or invalid required fields");
            }
            if ("INTERNAL".equals(transfer_type)) {
                if (destination_account_id == null || destination_account_id.equals(source_account_id)
                        || destination_iban != null) {
                    throw new IllegalArgumentException("INTERNAL requires a different destination_account_id and no destination_iban");
                }
            } else if ("EXTERNAL".equals(transfer_type)) {
                if (destination_account_id != null || destination_iban == null
                        || !destination_iban.matches("^IR[0-9]{24}$")) {
                    throw new IllegalArgumentException("EXTERNAL requires destination_iban and no destination_account_id");
                }
            } else {
                throw new IllegalArgumentException("transfer_type must be INTERNAL or EXTERNAL");
            }
            occurred_at = occurred_at.withOffsetSameInstant(ZoneOffset.UTC);
        }
    }

    public record RiskAssessment(
            @JsonProperty("decision_id") UUID decisionId,
            @JsonProperty("transaction_id") UUID transactionId,
            @JsonProperty("decision") String decision,
            @JsonProperty("evaluated_at") OffsetDateTime evaluatedAt,
            @JsonProperty("reasons") List<DecisionReason> reasons) {
    }

    public record DecisionReason(
            @JsonProperty("code") String code,
            @JsonProperty("message") String message,
            @JsonProperty("rule_id") UUID ruleId,
            @JsonProperty("rule_revision") Integer ruleRevision,
            @JsonProperty("rule_snapshot") JsonNode ruleSnapshot) {
        public DecisionReason(String code, String message, UUID ruleId, Integer ruleRevision) {
            this(code, message, ruleId, ruleRevision, null);
        }
    }

    public static class S4ConfigurationException extends RuntimeException {
        public S4ConfigurationException(String message) { super(message); }
    }
    public static class S4AuthenticationException extends RuntimeException {
        public S4AuthenticationException(String message) { super(message); }
        public S4AuthenticationException(String message, Throwable cause) { super(message, cause); }
    }
    public static class S4ForbiddenException extends RuntimeException {
        public S4ForbiddenException(String message, Throwable cause) { super(message, cause); }
    }
    public static class S4ConflictException extends RuntimeException {
        public S4ConflictException(String message, Throwable cause) { super(message, cause); }
    }
    public static class S4RequestRejectedException extends RuntimeException {
        public S4RequestRejectedException(String message, Throwable cause) { super(message, cause); }
    }
    public static class S4NotFoundException extends RuntimeException {
        public S4NotFoundException(String message, Throwable cause) { super(message, cause); }
    }
    public static class S4UnavailableException extends RuntimeException {
        public S4UnavailableException(String message) { super(message); }
        public S4UnavailableException(String message, Throwable cause) { super(message, cause); }
    }
    public static class S4TimeoutException extends S4UnavailableException {
        public S4TimeoutException(String message, Throwable cause) { super(message, cause); }
    }
}
