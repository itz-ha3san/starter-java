package edu.softwarelab.starter.integration.s1;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.time.Duration;
import java.time.Instant;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

/**
 * OAuth2 Client-Credentials client for S3's dedicated S1 account-recheck scope.
 * Tokens are held only in memory, refreshed before expiry, and never logged or
 * persisted. This identity is independent from user Customer/Owner JWTs and S4.
 */
@Component
public class S1ServiceTokenClient {
    static final String TOKEN_PATH = "/api/v1/auth/service-token";
    static final String REQUIRED_SCOPE = "accounts.transfer:recheck";
    private static final int MAX_TOKEN_LENGTH = 8192;
    private static final long REFRESH_MARGIN_SECONDS = 30;
    private static final long MAX_TOKEN_LIFETIME_SECONDS = 300;

    private final RestClient restClient;
    private final String clientId;
    private final String clientSecret;
    private final boolean enabled;
    private final Clock clock;
    private volatile CachedToken cachedToken;

    @Autowired
    public S1ServiceTokenClient(
            RestClient.Builder builder,
            @Value("${s1.base-url:http://localhost:8081}") String baseUrl,
            @Value("${s1.recheck.client-id:}") String clientId,
            @Value("${s1.recheck.client-secret:}") String clientSecret,
            @Value("${s1.recheck.enabled:false}") boolean enabled,
            @Value("${s1.recheck.connect-timeout-ms:500}") int connectTimeoutMs,
            @Value("${s1.recheck.read-timeout-ms:2000}") int readTimeoutMs) {
        this(builder, baseUrl, clientId, clientSecret, enabled,
                connectTimeoutMs, readTimeoutMs, Clock.systemUTC());
    }

    S1ServiceTokenClient(RestClient.Builder builder, String baseUrl,
                         String clientId, String clientSecret, boolean enabled,
                         int connectTimeoutMs, int readTimeoutMs, Clock clock) {
        if (connectTimeoutMs < 1 || readTimeoutMs < 1) {
            throw new IllegalArgumentException("S1 recheck token HTTP timeouts must be positive");
        }
        boolean hasBaseUrl = baseUrl != null && !baseUrl.isBlank();
        this.clientId = clientId == null ? "" : clientId.trim();
        this.clientSecret = clientSecret == null ? "" : clientSecret;
        if (enabled && hasBaseUrl) validateBaseUrl(baseUrl);
        this.enabled = enabled && hasBaseUrl
                && !this.clientId.isBlank() && !this.clientSecret.isBlank();
        this.clock = clock;
        var factory = new org.springframework.http.client.SimpleClientHttpRequestFactory() {
            @Override
            protected void prepareConnection(HttpURLConnection connection, String httpMethod)
                    throws IOException {
                super.prepareConnection(connection, httpMethod);
                // Never forward HTTP Basic client credentials through a redirect.
                connection.setInstanceFollowRedirects(false);
            }
        };
        factory.setConnectTimeout(Duration.ofMillis(connectTimeoutMs));
        factory.setReadTimeout(Duration.ofMillis(readTimeoutMs));
        String effectiveBaseUrl = hasBaseUrl ? baseUrl : "https://s1-not-configured.invalid";
        this.restClient = builder.baseUrl(effectiveBaseUrl).requestFactory(factory).build();
    }

    private static void validateBaseUrl(String baseUrl) {
        final URI uri;
        try {
            uri = URI.create(baseUrl);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("S1 service base URL is invalid", ex);
        }
        String host = uri == null ? null : uri.getHost();
        boolean loopbackHttp = "http".equalsIgnoreCase(uri == null ? null : uri.getScheme())
                && host != null
                && ("localhost".equalsIgnoreCase(host)
                    || "127.0.0.1".equals(host) || "::1".equals(host));
        boolean platformAccountHttp = "http".equalsIgnoreCase(uri == null ? null : uri.getScheme())
                && ("account".equalsIgnoreCase(host) || "host.docker.internal".equalsIgnoreCase(host))
                && uri.getPort() == 8081;
        boolean localHttp = loopbackHttp || platformAccountHttp;
        boolean https = uri != null && "https".equalsIgnoreCase(uri.getScheme())
                && uri.getHost() != null;
        if ((!https && !localHttp) || uri.getUserInfo() != null
                || uri.getQuery() != null || uri.getFragment() != null) {
            throw new IllegalArgumentException(
                    "S1 service credentials may only be sent to a pinned HTTPS endpoint outside local development");
        }
    }

    public boolean isEnabled() {
        return enabled;
    }

    public String accessToken() {
        if (!enabled) throw new ConfigurationException();
        CachedToken current = cachedToken;
        Instant now = Instant.now(clock);
        if (isUsable(current, now)) return current.value();

        synchronized (this) {
            current = cachedToken;
            now = Instant.now(clock);
            if (isUsable(current, now)) return current.value();
            cachedToken = acquireToken(now);
            return cachedToken.value();
        }
    }

    /** Invalidate only the token that received an upstream 401, avoiding races. */
    public synchronized void invalidate(String rejectedToken) {
        if (cachedToken != null && cachedToken.value().equals(rejectedToken)) {
            cachedToken = null;
        }
    }

    private boolean isUsable(CachedToken token, Instant now) {
        return token != null && now.isBefore(token.expiresAt().minusSeconds(REFRESH_MARGIN_SECONDS));
    }

    private CachedToken acquireToken(Instant now) {
        if (!"s3-payment-service".equals(clientId)
                || clientSecret.getBytes(StandardCharsets.UTF_8).length < 32) {
            throw new ConfigurationException();
        }

        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("grant_type", "client_credentials");
        form.add("scope", REQUIRED_SCOPE);

        try {
            TokenResponse response = restClient.post()
                    .uri(TOKEN_PATH)
                    .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                    .accept(MediaType.APPLICATION_JSON)
                    .headers(headers -> headers.setBasicAuth(
                            clientId, clientSecret, StandardCharsets.UTF_8))
                    .body(form)
                    .retrieve()
                    .body(TokenResponse.class);

            if (response == null
                    || response.access_token() == null
                    || response.access_token().isBlank()
                    || response.access_token().length() > MAX_TOKEN_LENGTH
                    || response.access_token().chars().anyMatch(Character::isWhitespace)
                    || !"Bearer".equals(response.token_type())
                    || response.expires_in() <= REFRESH_MARGIN_SECONDS
                    || response.expires_in() > MAX_TOKEN_LIFETIME_SECONDS
                    || !hasRequiredScope(response.scope())) {
                throw new ServiceUnavailableException(
                        "S1 returned an invalid service-token response");
            }

            return new CachedToken(response.access_token(),
                    now.plusSeconds(response.expires_in()));
        } catch (ConfigurationException | ServiceUnavailableException ex) {
            throw ex;
        } catch (RestClientResponseException ex) {
            // Do not surface the upstream response body: it may contain details
            // that should not be exposed or logged by S3.
            throw new ServiceUnavailableException(
                    "S1 service-token endpoint rejected or failed the client-credentials request", ex);
        } catch (RestClientException ex) {
            throw new ServiceUnavailableException(
                    "S1 service-token endpoint is unavailable", ex);
        }
    }

    private static boolean hasRequiredScope(String scope) {
        // This client is provisioned for exactly one permission. Do not accept
        // a token that also grants broader/extra account or payment scopes.
        return REQUIRED_SCOPE.equals(scope == null ? null : scope.trim());
    }

    private record CachedToken(String value, Instant expiresAt) { }

    public record TokenResponse(String access_token, String token_type,
                                long expires_in, String scope) { }

    public static class ConfigurationException extends RuntimeException {
        public ConfigurationException() {
            super("S1 service revalidation client credentials are not configured");
        }
    }

    public static class ServiceUnavailableException extends RuntimeException {
        public ServiceUnavailableException(String message) { super(message); }
        public ServiceUnavailableException(String message, Throwable cause) { super(message, cause); }
    }
}
