package edu.softwarelab.starter.config;

import java.net.URI;

import edu.softwarelab.starter.integration.s4.S4CallbackJwtVerifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/**
 * Fail-fast validation for dependencies required by the production payment
 * path. Optional local/test integrations must not silently become production
 * defaults: a missing provider would otherwise leave durable Saga work pending.
 */
@Component
@Profile("production")
public final class ProductionDependencyConfigurationValidator {

    private static final long MIN_REST_HOLD_TTL_SECONDS = 10_800L; // 2h S5 inquiry deadline + 1h recovery buffer

    public ProductionDependencyConfigurationValidator(
            @Value("${s1.base-url:}") String s1BaseUrl,
            @Value("${s1.allow-insecure-http:false}") boolean s1AllowInsecureHttp,
            @Value("${s1.owner-jwt.jwks-uri:}") String s1OwnerJwksUri,
            @Value("${s3.auth.enabled:false}") boolean ownerJwtAuthenticationEnabled,
            @Value("${s2.transport:REST}") String s2Transport,
            @Value("${spring.kafka.bootstrap-servers:}") String kafkaBootstrapServers,
            @Value("${s2.rest.base-url:}") String s2RestBaseUrl,
            @Value("${s2.rest.allow-insecure-http:false}") boolean s2RestAllowInsecureHttp,
            @Value("${s2.rest.service-token:}") String s2RestServiceToken,
            @Value("${s2.rest.clearing-account-id:}") String s2RestClearingAccountId,
            @Value("${s2.rest.contract-accepted:false}") boolean s2RestContractAccepted,
            @Value("${s2.rest.hold-ttl-seconds:10800}") long s2RestHoldTtlSeconds,
            @Value("${s4.rsk.base-url:}") String s4BaseUrl,
            @Value("${s4.rsk.allow-insecure-http:false}") boolean s4AllowInsecureHttp,
            @Value("${s4.rsk.username:}") String s4Username,
            @Value("${s4.rsk.password:}") String s4Password,
            @Value("${s4.callback.jwks-uri:}") String s4CallbackJwksUri,
            S4CallbackJwtVerifier s4CallbackJwtVerifier,
            @Value("${s5.webhook.current-secret:}") String s5WebhookCurrentSecret,
            @Value("${s5.webhook.previous-secret:}") String s5WebhookPreviousSecret,
            @Value("${s3.neighbor.status-bearer-token:}") String neighborStatusBearerToken) {
        validate(s1BaseUrl, s1AllowInsecureHttp, s1OwnerJwksUri, ownerJwtAuthenticationEnabled,
                s2Transport, kafkaBootstrapServers, s2RestBaseUrl, s2RestServiceToken,
                s2RestClearingAccountId, s4BaseUrl, s4AllowInsecureHttp, s4Username, s4Password, s4CallbackJwksUri,
                s4CallbackJwtVerifier != null && s4CallbackJwtVerifier.isConfigured(),
                s5WebhookCurrentSecret, neighborStatusBearerToken);
        validatePreviousWebhookSecret(s5WebhookCurrentSecret, s5WebhookPreviousSecret, neighborStatusBearerToken);
        if (s2RestAllowInsecureHttp) {
            throw new IllegalStateException("Production must not enable S2_REST_ALLOW_INSECURE_HTTP");
        }
        if (s2Transport != null && "REST".equalsIgnoreCase(s2Transport.trim())) {
            requireRestContractAccepted(s2RestContractAccepted);
            requireRestHoldTtl(s2RestHoldTtlSeconds);
        }
    }

    static void validate(
            String s1BaseUrl,
            boolean s1AllowInsecureHttp,
            String s1OwnerJwksUri,
            boolean ownerJwtAuthenticationEnabled,
            String s2Transport,
            String kafkaBootstrapServers,
            String s2RestBaseUrl,
            String s2RestServiceToken,
            String s2RestClearingAccountId,
            String s4BaseUrl,
            boolean s4AllowInsecureHttp,
            String s4Username,
            String s4Password,
            String s4CallbackJwksUri,
            boolean s4CallbackJwtVerifierConfigured,
            String s5WebhookCurrentSecret,
            String neighborStatusBearerToken) {
        if (s1AllowInsecureHttp) {
            throw new IllegalStateException("Production must not enable S1_ALLOW_INSECURE_HTTP");
        }
        if (s4AllowInsecureHttp) {
            throw new IllegalStateException("Production must not enable S4_RSK_ALLOW_INSECURE_HTTP");
        }

        requireHttps(s1BaseUrl, "S1_BASE_URL");
        if (ownerJwtAuthenticationEnabled) {
            requireHttps(s1OwnerJwksUri, "S1_OWNER_JWKS_URI");
        } else if (s1OwnerJwksUri != null && !s1OwnerJwksUri.isBlank()) {
            requireHttps(s1OwnerJwksUri, "S1_OWNER_JWKS_URI");
        }

        requireHttps(s4BaseUrl, "S4_RSK_BASE_URL");
        requireNonBlank(s4Username, "S4_RSK_USERNAME");
        requireNonBlank(s4Password, "S4_RSK_PASSWORD");
        requireHttps(s4CallbackJwksUri, "S4_CALLBACK_JWKS_URI");
        if (!s4CallbackJwtVerifierConfigured) {
            throw new IllegalStateException(
                    "Production requires a complete S4 callback RS256 verifier (JWKS, issuer, audience, subject, and safe clock skew)");
        }

        requireSecret(s5WebhookCurrentSecret, "S5_TO_S3_WEBHOOK_SECRET");
        requireSecret(neighborStatusBearerToken, "S3_NEIGHBOR_STATUS_BEARER_TOKEN");
        if (s5WebhookCurrentSecret.equals(neighborStatusBearerToken)) {
            throw new IllegalStateException(
                    "S5_TO_S3_WEBHOOK_SECRET and S3_NEIGHBOR_STATUS_BEARER_TOKEN must be different secrets");
        }

        String transport = s2Transport == null ? "" : s2Transport.trim().toUpperCase(java.util.Locale.ROOT);
        switch (transport) {
            case "KAFKA" -> requireRemoteKafkaBootstrapServers(kafkaBootstrapServers);
            case "REST" -> {
                requireHttps(s2RestBaseUrl, "S2_REST_BASE_URL");
                requireSecret(s2RestServiceToken, "S2_REST_SERVICE_TOKEN");
                requireCanonicalUuid(s2RestClearingAccountId, "S2_REST_CLEARING_ACCOUNT_ID");
            }
            default -> throw new IllegalStateException("S2_TRANSPORT must be KAFKA or REST in production");
        }
    }


    private static void validatePreviousWebhookSecret(
            String currentSecret, String previousSecret, String neighborStatusSecret) {
        if (previousSecret == null || previousSecret.isBlank()) return;
        requireSecret(previousSecret, "S5_TO_S3_WEBHOOK_PREVIOUS_SECRET");
        if (previousSecret.equals(currentSecret) || previousSecret.equals(neighborStatusSecret)) {
            throw new IllegalStateException(
                    "S5_TO_S3_WEBHOOK_PREVIOUS_SECRET must differ from the current webhook and neighbor secrets");
        }
    }

    private static void requireHttps(String value, String propertyName) {
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(propertyName + " is required in production");
        }
        final URI uri;
        try {
            uri = URI.create(value);
        } catch (IllegalArgumentException ex) {
            throw new IllegalStateException(propertyName + " must be a valid HTTPS URL", ex);
        }
        if (!uri.isAbsolute() || !"https".equalsIgnoreCase(uri.getScheme())
                || uri.getHost() == null || uri.getUserInfo() != null
                || uri.getFragment() != null || uri.getQuery() != null) {
            throw new IllegalStateException(
                    propertyName + " must be an absolute HTTPS URL without credentials, query, or fragment");
        }
        requireNonLocalHttpsHost(uri.getHost(), propertyName);
    }

    private static void requireNonLocalHttpsHost(String host, String propertyName) {
        String normalized = host.toLowerCase(java.util.Locale.ROOT);
        boolean local = normalized.equals("localhost") || normalized.endsWith(".localhost")
                || normalized.equals("host.docker.internal")
                || normalized.equals("::1") || normalized.equals("::")
                || normalized.equals("0:0:0:0:0:0:0:0") || normalized.equals("0.0.0.0")
                || normalized.startsWith("127.")
                || normalized.startsWith("10.")
                || normalized.startsWith("192.168.")
                || normalized.startsWith("169.254.")
                || (normalized.startsWith("172.")
                    && isPrivateIpv4SecondOctet(normalized));
        if (local) {
            throw new IllegalStateException(
                    propertyName + " must not point to a loopback, link-local, or private host in production");
        }
    }

    private static boolean isPrivateIpv4SecondOctet(String normalized) {
        String[] parts = normalized.split("\\.", 3);
        if (parts.length < 2) return false;
        try {
            int second = Integer.parseInt(parts[1]);
            return second >= 16 && second <= 31;
        } catch (NumberFormatException ex) {
            return false;
        }
    }

    private static void requireRemoteKafkaBootstrapServers(String value) {
        requireNonBlank(value, "KAFKA_BOOTSTRAP_SERVERS");
        for (String entry : value.split(",")) {
            String server = entry.trim();
            if (server.isEmpty() || server.chars().anyMatch(Character::isWhitespace)
                    || server.contains("/") || server.contains("@")) {
                throw new IllegalStateException(
                        "KAFKA_BOOTSTRAP_SERVERS must contain comma-separated host:port entries");
            }

            final String host;
            final String portText;
            if (server.startsWith("[")) {
                int closingBracket = server.indexOf(']');
                if (closingBracket < 2 || closingBracket == server.length() - 1
                        || server.charAt(closingBracket + 1) != ':') {
                    throw new IllegalStateException(
                            "KAFKA_BOOTSTRAP_SERVERS contains an invalid bracketed IPv6 endpoint");
                }
                host = server.substring(1, closingBracket);
                portText = server.substring(closingBracket + 2);
            } else {
                int colon = server.lastIndexOf(':');
                if (colon <= 0 || colon != server.indexOf(':')) {
                    throw new IllegalStateException(
                            "KAFKA_BOOTSTRAP_SERVERS entries must use host:port (bracket IPv6 addresses)");
                }
                host = server.substring(0, colon);
                portText = server.substring(colon + 1);
            }
            if (host.isBlank() || !portText.matches("[0-9]{1,5}")) {
                throw new IllegalStateException("KAFKA_BOOTSTRAP_SERVERS must contain a valid numeric port");
            }
            int port = Integer.parseInt(portText);
            if (port < 1 || port > 65_535) {
                throw new IllegalStateException("KAFKA_BOOTSTRAP_SERVERS port must be between 1 and 65535");
            }

            String normalizedHost = host.toLowerCase(java.util.Locale.ROOT);
            if (normalizedHost.equals("localhost") || normalizedHost.endsWith(".localhost")
                    || normalizedHost.equals("::") || normalizedHost.equals("0:0:0:0:0:0:0:0")
                    || normalizedHost.equals("::1") || normalizedHost.equals("0.0.0.0")
                    || normalizedHost.startsWith("127.")) {
                throw new IllegalStateException(
                        "Production KAFKA_BOOTSTRAP_SERVERS must not point to loopback or wildcard addresses");
            }
        }
    }

    /**
     * The currently supplied S2 1.0.0 contract does not define the operation
     * receipt endpoints or service-token authentication used by this adapter.
     * Enabling the REST Saga therefore requires an explicit deployment-time
     * acknowledgement after S2 publishes and jointly accepts the complete v3 contract.
     */
    static void requireRestContractAccepted(boolean accepted) {
        if (!accepted) {
            throw new IllegalStateException(
                    "S2 REST transport is disabled until the complete S2 v3 REST contract is jointly accepted; "
                            + "set S2_REST_CONTRACT_ACCEPTED=true only after provider validation");
        }
    }

    /**
     * S5 inquiry is permitted to remain unresolved for two hours. Keep the
     * S2 REST Hold alive for that full window plus one hour for late delivery
     * and operator recovery; an expiring Hold must not race a late SETTLED result.
     */
    static void requireRestHoldTtl(long ttlSeconds) {
        if (ttlSeconds < MIN_REST_HOLD_TTL_SECONDS) {
            throw new IllegalStateException(
                    "S2_REST_HOLD_TTL_SECONDS must be at least 10800 seconds "
                            + "(2h S5 inquiry window plus 1h recovery buffer)");
        }
    }

    private static void requireCanonicalUuid(String value, String propertyName) {
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(propertyName + " is required when S2_TRANSPORT=REST");
        }
        try {
            java.util.UUID parsed = java.util.UUID.fromString(value);
            if (!parsed.toString().equals(value)) {
                throw new IllegalStateException(propertyName + " must be a canonical UUID");
            }
        } catch (IllegalArgumentException ex) {
            throw new IllegalStateException(propertyName + " must be a canonical UUID", ex);
        }
    }

    private static void requireNonBlank(String value, String propertyName) {
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(propertyName + " is required in production");
        }
    }

    private static void requireSecret(String value, String propertyName) {
        if (value == null || value.length() < 32 || value.length() > 4096
                || value.chars().anyMatch(Character::isWhitespace)) {
            throw new IllegalStateException(
                    propertyName + " must be provided as a 32-4096 character non-whitespace secret");
        }
    }
}
