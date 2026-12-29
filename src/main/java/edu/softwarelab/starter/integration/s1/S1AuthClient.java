package edu.softwarelab.starter.integration.s1;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.time.Duration;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.BufferingClientHttpRequestFactory;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

/**
 * Thin proxy client for S1 {@code POST /api/v1/auth/login} so the browser can
 * authenticate with S1 through the same origin without pasting raw JWTs.
 * Credentials and returned tokens are never logged or stored.
 */
@Component
public class S1AuthClient {
    static final String LOGIN_PATH = "/api/v1/auth/login";

    private final RestClient restClient;
    private final boolean configured;

    @Autowired
    public S1AuthClient(
            RestClient.Builder builder,
            @Value("${s1.base-url:}") String baseUrl,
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

        SimpleClientHttpRequestFactory simpleFactory = new SimpleClientHttpRequestFactory() {
            @Override
            protected void prepareConnection(HttpURLConnection connection, String httpMethod) throws IOException {
                super.prepareConnection(connection, httpMethod);
                connection.setInstanceFollowRedirects(false);
            }
        };
        simpleFactory.setConnectTimeout(Duration.ofMillis(connectTimeoutMs));
        simpleFactory.setReadTimeout(Duration.ofMillis(readTimeoutMs));
        this.restClient = builder
                .baseUrl(endpoint.toString())
                .requestFactory(new BufferingClientHttpRequestFactory(simpleFactory))
                .build();
    }

    public String login(String nationalCode, String password) {
        if (!configured) {
            throw new S1AccountClient.S1UnavailableException("S1 base URL is not configured", null);
        }
        try {
            LoginResponse response = restClient.post()
                    .uri(LOGIN_PATH)
                    .contentType(MediaType.APPLICATION_JSON)
                    .accept(MediaType.APPLICATION_JSON)
                    .body(new LoginRequest(nationalCode, password))
                    .retrieve()
                    .body(LoginResponse.class);
            if (response == null || response.accessToken() == null || response.accessToken().isBlank()) {
                throw new S1AccountClient.S1UnavailableException("S1 login returned no access_token", null);
            }
            return response.accessToken();
        } catch (RestClientResponseException ex) {
            int code = ex.getStatusCode().value();
            if (code == 400 || code == 401 || code == 403) {
                throw new S1AccountClient.S1AuthenticationException("S1 rejected login credentials", ex);
            }
            throw new S1AccountClient.S1UnavailableException("S1 login failed with status " + code, ex);
        } catch (RestClientException ex) {
            throw new S1AccountClient.S1UnavailableException("S1 login endpoint unavailable", ex);
        }
    }

    private static URI validateBaseUri(String baseUrl, boolean allowInsecureHttp) {
        URI uri = URI.create(baseUrl);
        String scheme = uri.getScheme();
        String host = uri.getHost();
        if (!uri.isAbsolute() || host == null || uri.getUserInfo() != null
                || uri.getQuery() != null || uri.getFragment() != null
                || !("https".equalsIgnoreCase(scheme) || "http".equalsIgnoreCase(scheme))) {
            throw new IllegalArgumentException("S1 base URL must be an absolute HTTP(S) origin");
        }
        boolean loopback = "localhost".equalsIgnoreCase(host)
                || "127.0.0.1".equals(host) || "::1".equals(host);
        boolean platformAccountService = "account".equalsIgnoreCase(host) && uri.getPort() == 8081;
        if (!"https".equalsIgnoreCase(scheme) && !loopback && !platformAccountService && !allowInsecureHttp) {
            throw new IllegalArgumentException("S1 must use HTTPS outside loopback or account:8081");
        }
        return uri;
    }

    record LoginRequest(
            @JsonProperty("national_code") String nationalCode,
            @JsonProperty("password") String password) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record LoginResponse(@JsonProperty("access_token") String accessToken) {}
}
