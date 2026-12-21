package edu.softwarelab.starter.integration.s1;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.time.Duration;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonProperty;
import edu.softwarelab.starter.domain.Transfer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

/**
 * Calls S1's service-to-service current-account revalidation endpoint.
 * Only S1's scoped client-credentials access token is forwarded; no customer
 * credential or Owner JWT is stored or reused after the original request.
 */
@Component
public class S1TransferRecheckClient {
    static final String RECHECK_PATH = "/api/v1/accounts/transfer-recheck";

    private final RestClient restClient;
    private final S1ServiceTokenClient tokenClient;

    @Autowired
    public S1TransferRecheckClient(
            RestClient.Builder builder,
            S1ServiceTokenClient tokenClient,
            @Value("${s1.base-url:http://localhost:8081}") String baseUrl,
            @Value("${s1.recheck.enabled:false}") boolean enabled,
            @Value("${s1.recheck.connect-timeout-ms:500}") int connectTimeoutMs,
            @Value("${s1.recheck.read-timeout-ms:2000}") int readTimeoutMs) {
        if (connectTimeoutMs < 1 || readTimeoutMs < 1) {
            throw new IllegalArgumentException("S1 transfer-recheck timeouts must be positive");
        }
        // The client is not used while revalidation is disabled. Internal Compose
        // HTTP service discovery is acceptable only in that inactive state.
        if (enabled && baseUrl != null && !baseUrl.isBlank()) validateBaseUrl(baseUrl);
        var factory = new org.springframework.http.client.SimpleClientHttpRequestFactory() {
            @Override
            protected void prepareConnection(HttpURLConnection connection, String httpMethod)
                    throws IOException {
                super.prepareConnection(connection, httpMethod);
                // A service Bearer token must never be forwarded to a redirect target.
                connection.setInstanceFollowRedirects(false);
            }
        };
        factory.setConnectTimeout(Duration.ofMillis(connectTimeoutMs));
        factory.setReadTimeout(Duration.ofMillis(readTimeoutMs));
        String effectiveBaseUrl = baseUrl == null || baseUrl.isBlank()
                ? "https://s1-not-configured.invalid" : baseUrl;
        this.restClient = builder.baseUrl(effectiveBaseUrl).requestFactory(factory).build();
        this.tokenClient = tokenClient;
    }

    private static void validateBaseUrl(String baseUrl) {
        final URI uri;
        try {
            uri = URI.create(baseUrl);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("S1 transfer-recheck base URL is invalid", ex);
        }
        String host = uri.getHost();
        boolean loopbackHttp = "http".equalsIgnoreCase(uri.getScheme())
                && host != null
                && ("localhost".equalsIgnoreCase(host)
                    || "127.0.0.1".equals(host) || "::1".equals(host));
        boolean platformAccountHttp = "http".equalsIgnoreCase(uri.getScheme())
                && ("account".equalsIgnoreCase(host) || "host.docker.internal".equalsIgnoreCase(host))
                && uri.getPort() == 8081;
        boolean localHttp = loopbackHttp || platformAccountHttp;
        boolean https = "https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null;
        if ((!https && !localHttp) || uri.getUserInfo() != null
                || uri.getQuery() != null || uri.getFragment() != null) {
            throw new IllegalArgumentException(
                    "S1 transfer-recheck endpoint must use pinned HTTPS outside local development");
        }
    }

    public TransferRecheckResponse recheck(Transfer transfer, String correlationId) {
        TransferRecheckRequest request = TransferRecheckRequest.from(transfer);
        String accessToken = tokenClient.accessToken();
        try {
            return postRecheck(request, accessToken, correlationId);
        } catch (RestClientResponseException ex) {
            if (ex.getStatusCode().value() != 401) {
                throw new ServiceUnavailableException(
                        "S1 transfer-recheck endpoint returned an unexpected HTTP status", ex);
            }
            // Access token may have been revoked or expired at the resource
            // server. Refresh once and retry the read-only recheck exactly once.
            tokenClient.invalidate(accessToken);
            String refreshed = tokenClient.accessToken();
            try {
                return postRecheck(request, refreshed, correlationId);
            } catch (RestClientException retryFailure) {
                throw new ServiceUnavailableException(
                        "S1 transfer-recheck retry failed", retryFailure);
            }
        } catch (RestClientException ex) {
            throw new ServiceUnavailableException(
                    "S1 transfer-recheck endpoint is unavailable", ex);
        }
    }

    private TransferRecheckResponse postRecheck(TransferRecheckRequest request,
                                                String accessToken,
                                                String correlationId) {
        TransferRecheckResponse response = restClient.post()
                .uri(RECHECK_PATH)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + accessToken)
                .headers(headers -> {
                    if (correlationId != null && !correlationId.isBlank()) {
                        headers.set("X-Correlation-ID", correlationId);
                    }
                })
                .body(request)
                .retrieve()
                .body(TransferRecheckResponse.class);
        if (response == null) {
            throw new ServiceUnavailableException("S1 returned an empty transfer-recheck response");
        }
        return response;
    }

    public record TransferRecheckRequest(
            @JsonProperty("transaction_id") UUID transaction_id,
            @JsonProperty("owner_id") UUID owner_id,
            @JsonProperty("transfer_type") String transfer_type,
            @JsonProperty("source_account_id") UUID source_account_id,
            @JsonProperty("destination_account_id") UUID destination_account_id,
            @JsonProperty("destination_iban") String destination_iban,
            @JsonProperty("amount") long amount,
            @JsonProperty("currency") String currency) {

        static TransferRecheckRequest from(Transfer transfer) {
            if (transfer == null || transfer.id() == null
                    || transfer.ownerId() == null || transfer.sourceAccountId() == null
                    || transfer.amount() <= 0 || !"IRR".equals(transfer.currency())) {
                throw new S1ServiceTokenClient.ConfigurationException();
            }
            if (transfer.isInternal()) {
                if (transfer.destAccountId() == null
                        || transfer.destIban() != null) {
                    throw new ServiceUnavailableException(
                            "Persisted internal transfer has incomplete destination identity");
                }
            } else if (transfer.destIban() == null || transfer.destIban().isBlank()
                    || transfer.destAccountId() != null) {
                throw new ServiceUnavailableException(
                        "Persisted external transfer has incomplete destination identity");
            }

            return new TransferRecheckRequest(
                    transfer.id(),
                    transfer.ownerId(),
                    transfer.isInternal() ? "INTERNAL" : "EXTERNAL",
                    transfer.sourceAccountId(),
                    transfer.destAccountId(),
                    transfer.destIban(),
                    transfer.amount(),
                    transfer.currency());
        }
    }

    public record Money(long amount, String currency) { }

    public record SourceAccount(
            @JsonProperty("account_id") UUID account_id,
            @JsonProperty("owner_id") UUID owner_id,
            @JsonProperty("active") Boolean active,
            @JsonProperty("owner_active") Boolean owner_active,
            @JsonProperty("limit") Money limit) { }

    public record DestinationAccount(
            @JsonProperty("found") Boolean found,
            @JsonProperty("account_id") UUID account_id,
            @JsonProperty("active") Boolean active,
            @JsonProperty("owner_active") Boolean owner_active) { }

    public record TransferRecheckResponse(
            @JsonProperty("transaction_id") UUID transaction_id,
            @JsonProperty("eligible") Boolean eligible,
            @JsonProperty("reason_code") String reason_code,
            @JsonProperty("checked_at") java.time.OffsetDateTime checked_at,
            @JsonProperty("source") SourceAccount source,
            @JsonProperty("destination") DestinationAccount destination) { }

    public static class ServiceUnavailableException extends RuntimeException {
        public ServiceUnavailableException(String message) { super(message); }
        public ServiceUnavailableException(String message, Throwable cause) { super(message, cause); }
    }
}
