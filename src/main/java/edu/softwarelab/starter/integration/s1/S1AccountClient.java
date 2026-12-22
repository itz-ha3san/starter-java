package edu.softwarelab.starter.integration.s1;

import java.util.UUID;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import edu.softwarelab.starter.integration.OutboundHttpRetry;

import org.springframework.beans.factory.annotation.Value;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.http.client.JdkClientHttpRequestFactory;

/** HTTP consumer for S1 auth/me and the transfer-check OpenAPI 1.1.0 contract. */
@Component
public class S1AccountClient {
    private static final Logger log = LoggerFactory.getLogger(S1AccountClient.class);
    static final String TRANSFER_CHECK_PATH = "/api/v1/accounts/transfer-check";
    static final String CURRENT_USER_PATH = "/api/v1/auth/me";

    private final RestClient restClient;
    private final boolean configured;

    public S1AccountClient(String baseUrl) {
        this(RestClient.builder(), baseUrl, 500, 2_000, false);
    }

    public S1AccountClient(String baseUrl, int connectTimeoutMs, int readTimeoutMs) {
        this(RestClient.builder(), baseUrl, connectTimeoutMs, readTimeoutMs, false);
    }

    @Autowired
    public S1AccountClient(
            RestClient.Builder builder,
            @Value("${s1.base-url}") String baseUrl,
            @Value("${s1.connect-timeout-ms:500}") int connectTimeoutMs,
            @Value("${s1.read-timeout-ms:2000}") int readTimeoutMs,
            @Value("${s1.allow-insecure-http:false}") boolean allowInsecureHttp) {
        if (connectTimeoutMs < 1 || readTimeoutMs < 1) {
            throw new IllegalArgumentException("S1 HTTP timeouts must be positive");
        }
        boolean endpointConfigured = baseUrl != null && !baseUrl.isBlank();
        URI endpoint = endpointConfigured
                ? validateBaseUri(baseUrl, allowInsecureHttp)
                : URI.create("https://s1-not-configured.invalid");
        this.configured = endpointConfigured;
        HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(connectTimeoutMs))
                // Never forward a bearer credential to a redirect target.
                .followRedirects(HttpClient.Redirect.NEVER)
                .version(HttpClient.Version.HTTP_1_1)
                .build();
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(Duration.ofMillis(readTimeoutMs));
        this.restClient = builder.baseUrl(endpoint.toString()).requestFactory(requestFactory).build();
    }

    private static URI validateBaseUri(String baseUrl, boolean allowInsecureHttp) {
        final URI uri;
        try {
            uri = URI.create(baseUrl);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("S1 base URL is invalid", ex);
        }
        String scheme = uri.getScheme();
        String host = uri.getHost();
        if (!uri.isAbsolute() || host == null || uri.getUserInfo() != null
                || uri.getQuery() != null || uri.getFragment() != null
                || !("https".equalsIgnoreCase(scheme) || "http".equalsIgnoreCase(scheme))) {
            throw new IllegalArgumentException("S1 base URL must be an absolute HTTP(S) origin without credentials or query");
        }
        boolean loopback = "localhost".equalsIgnoreCase(host)
                || "127.0.0.1".equals(host) || "::1".equals(host);
        boolean platformAccountService = "account".equalsIgnoreCase(host)
                && uri.getPort() == 8081;
        if (!"https".equalsIgnoreCase(scheme) && !loopback
                && !platformAccountService && !allowInsecureHttp) {
            throw new IllegalArgumentException(
                    "S1 must use HTTPS outside loopback or the isolated account:8081 endpoint; "
                            + "S1_ALLOW_INSECURE_HTTP is development-only");
        }
        return uri;
    }

    /**
     * Ask S1 to validate the customer access token and return only the canonical
     * user id needed for owner-scoped S3 queries. S3 never decodes the HS256 JWT.
     */
    public UUID getCurrentUserId(String bearerToken, String correlationId) {
        ensureConfigured();
        if (bearerToken == null || bearerToken.isBlank()
                || bearerToken.length() > 8192
                || bearerToken.chars().anyMatch(Character::isWhitespace)) {
            throw new IllegalArgumentException("S1 customer access token is required");
        }
        CurrentUserResponse response;
        try {
            response = restClient.get()
                    .uri(CURRENT_USER_PATH)
                    .accept(MediaType.APPLICATION_JSON)
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + bearerToken)
                    .headers(headers -> {
                        if (correlationId != null && !correlationId.isBlank()) {
                            headers.set("X-Correlation-ID", correlationId);
                        }
                    })
                    .retrieve()
                    .body(CurrentUserResponse.class);
        } catch (RestClientResponseException ex) {
            int status = ex.getStatusCode().value();
            log.warn("upstream_request destination=S1:{} result=http_error status={} correlation_id={}",
                    CURRENT_USER_PATH, status, safeCorrelation(correlationId));
            if (status == 401 || status == 403) {
                throw new S1AuthenticationException("S1 rejected the customer access token", ex);
            }
            if (status == 504) {
                throw new S1TimeoutException("S1 current-user lookup timed out", ex);
            }
            throw new S1UnavailableException("S1 current-user lookup returned HTTP " + status, ex);
        } catch (RestClientException ex) {
            boolean timeout = OutboundHttpRetry.isTimeout(ex);
            log.warn("upstream_request destination=S1:{} result={} correlation_id={}",
                    CURRENT_USER_PATH, timeout ? "timeout" : "transport_error", safeCorrelation(correlationId));
            if (timeout) {
                throw new S1TimeoutException("S1 current-user lookup exceeded its configured deadline", ex);
            }
            throw new S1UnavailableException("S1 current-user lookup failed", ex);
        }
        if (response == null || response.id() == null
                || !"ACTIVE".equals(response.status())
                || !"USER".equals(response.role())) {
            // S3 is a customer payment channel: staff identities are never
            // accepted as customer owners, even if S1 authenticates the staff token.
            throw new S1AuthenticationException("S1 did not resolve an active customer identity", null);
        }
        return response.id();
    }

    public TransferCheckResponse checkTransferAccounts(String sourceSheba,
                                                        String destinationSheba,
                                                        String bearerToken,
                                                        String correlationId) {
        ensureConfigured();
        if (bearerToken == null || bearerToken.isBlank()) {
            throw new IllegalArgumentException("S1 customer Bearer token is required");
        }
        TransferCheckResponse response;
        try {
            response = restClient.post()
                    .uri(TRANSFER_CHECK_PATH)
                    .contentType(MediaType.APPLICATION_JSON)
                    .accept(MediaType.APPLICATION_JSON)
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + bearerToken)
                    .headers(headers -> {
                        if (correlationId != null && !correlationId.isBlank()) {
                            headers.set("X-Correlation-ID", correlationId);
                        }
                    })
                    .body(new TransferCheckRequest(sourceSheba, destinationSheba))
                    .retrieve()
                    .body(TransferCheckResponse.class);
        } catch (RestClientResponseException ex) {
            int status = ex.getStatusCode().value();
            log.warn("upstream_request destination=S1:{} attempt=1 result=http_error status={} retryable=false correlation_id={}",
                    TRANSFER_CHECK_PATH, status, safeCorrelation(correlationId));
            if (status == 400) throw new S1RequestRejectedException("S1 rejected the transfer-check request", ex);
            if (status == 401) throw new S1AuthenticationException("S1 rejected the customer access token", ex);
            if (status == 404) throw new S1SourceAccountNotFoundException("S1 could not find the source account", ex);
            if (status == 504) throw new S1TimeoutException("S1 transfer-check timed out", ex);
            throw new S1UnavailableException("S1 returned HTTP " + status, ex);
        } catch (RestClientException ex) {
            boolean timeout = OutboundHttpRetry.isTimeout(ex);
            log.warn("upstream_request destination=S1:{} attempt=1 result={} status=- retryable=false correlation_id={}",
                    TRANSFER_CHECK_PATH, timeout ? "timeout" : "transport_error", safeCorrelation(correlationId));
            if (timeout) {
                throw new S1TimeoutException("S1 transfer-check exceeded its configured deadline", ex);
            }
            throw new S1UnavailableException("S1 transfer-check request failed", ex);
        }
        if (response == null || response.source() == null
                || response.source().account_id() == null
                || response.source().owner_id() == null
                || response.source().active() == null
                || response.source().limit() == null
                || response.source().limit().amount() < 0
                || !"IRR".equals(response.source().limit().currency())
                || response.destination() == null
                || response.destination().found() == null) {
            throw new S1UnavailableException("S1 returned an incomplete transfer-check response");
        }
        if (Boolean.TRUE.equals(response.destination().found())
                && (response.destination().account_id() == null
                    || response.destination().active() == null)) {
            throw new S1UnavailableException("S1 marked destination found without account identity/state");
        }
        if (Boolean.FALSE.equals(response.destination().found())
                && (response.destination().account_id() != null
                    || response.destination().active() != null)) {
            throw new S1UnavailableException("S1 returned inconsistent not-found destination fields");
        }
        log.info("upstream_request destination=S1:{} attempt=1 result=success correlation_id={}",
                TRANSFER_CHECK_PATH, safeCorrelation(correlationId));
        return response;
    }

    private void ensureConfigured() {
        if (!configured) {
            throw new S1UnavailableException("S1 integration is not configured");
        }
    }

    private static String safeCorrelation(String value) {
        return value == null || value.isBlank() ? "-" : value;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record CurrentUserResponse(UUID id, String status, String role) { }

    public record TransferCheckRequest(String source_sheba, String destination_sheba) {
        public TransferCheckRequest {
            requireSheba(source_sheba, "source_sheba");
            requireSheba(destination_sheba, "destination_sheba");
        }
        private static void requireSheba(String value, String field) {
            if (value == null || !value.matches("^IR[0-9]{24}$")) {
                throw new IllegalArgumentException(field + " must be an Iranian Sheba (IR + 24 digits)");
            }
        }
    }

    public record Money(long amount, String currency) { }
    public record SourceAccount(UUID account_id, UUID owner_id, Boolean active, Money limit) { }
    public record DestinationAccount(Boolean found, UUID account_id, Boolean active) { }
    public record TransferCheckResponse(SourceAccount source, DestinationAccount destination) { }

    public static class S1UnavailableException extends RuntimeException {
        public S1UnavailableException(String message) { super(message); }
        public S1UnavailableException(String message, Throwable cause) { super(message, cause); }
    }
    public static class S1RequestRejectedException extends RuntimeException {
        public S1RequestRejectedException(String message, Throwable cause) { super(message, cause); }
    }
    public static class S1AuthenticationException extends RuntimeException {
        public S1AuthenticationException(String message, Throwable cause) { super(message, cause); }
    }
    public static class S1SourceAccountNotFoundException extends RuntimeException {
        public S1SourceAccountNotFoundException(String message, Throwable cause) { super(message, cause); }
    }
    public static class S1TimeoutException extends RuntimeException {
        public S1TimeoutException(String message, Throwable cause) { super(message, cause); }
    }
}
