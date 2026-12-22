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

    public ProductionDependencyConfigurationValidator(
            @Value("${s1.base-url:}") String s1BaseUrl,
            @Value("${s1.allow-insecure-http:false}") boolean s1AllowInsecureHttp,
            @Value("${s1.owner-jwt.jwks-uri:}") String s1OwnerJwksUri,
            @Value("${s3.auth.enabled:false}") boolean ownerJwtAuthenticationEnabled,
            @Value("${s2.transport:KAFKA}") String s2Transport,
            @Value("${spring.kafka.bootstrap-servers:}") String kafkaBootstrapServers,
            @Value("${s2.rest.base-url:}") String s2RestBaseUrl,
            @Value("${s2.rest.service-token:}") String s2RestServiceToken,
            @Value("${s4.rsk.base-url:}") String s4BaseUrl,
            @Value("${s4.rsk.allow-insecure-http:false}") boolean s4AllowInsecureHttp,
            @Value("${s4.rsk.username:}") String s4Username,
            @Value("${s4.rsk.password:}") String s4Password,
            @Value("${s4.callback.jwks-uri:}") String s4CallbackJwksUri,
            S4CallbackJwtVerifier s4CallbackJwtVerifier,
            @Value("${s5.webhook.bearer-token:}") String s5WebhookBearerToken,
            @Value("${s3.neighbor.status-bearer-token:}") String neighborStatusBearerToken) {
        validate(s1BaseUrl, s1AllowInsecureHttp, s1OwnerJwksUri, ownerJwtAuthenticationEnabled,
                s2Transport, kafkaBootstrapServers, s2RestBaseUrl, s2RestServiceToken,
                s4BaseUrl, s4AllowInsecureHttp, s4Username, s4Password, s4CallbackJwksUri,
                s4CallbackJwtVerifier != null && s4CallbackJwtVerifier.isConfigured(),
                s5WebhookBearerToken, neighborStatusBearerToken);
    }

    /** Compatibility entry point for tests that model a fully configured S4 callback verifier. */
    static void validate(
            String s1BaseUrl,
            boolean s1AllowInsecureHttp,
            String s1OwnerJwksUri,
            boolean ownerJwtAuthenticationEnabled,
            String s2Transport,
            String kafkaBootstrapServers,
            String s2RestBaseUrl,
            String s2RestServiceToken,
            String s4BaseUrl,
            boolean s4AllowInsecureHttp,
            String s4Username,
            String s4Password,
            String s4CallbackJwksUri,
            String s5WebhookBearerToken,
            String neighborStatusBearerToken) {
        validate(s1BaseUrl, s1AllowInsecureHttp, s1OwnerJwksUri, ownerJwtAuthenticationEnabled,
                s2Transport, kafkaBootstrapServers, s2RestBaseUrl, s2RestServiceToken,
                s4BaseUrl, s4AllowInsecureHttp, s4Username, s4Password, s4CallbackJwksUri,
                true, s5WebhookBearerToken, neighborStatusBearerToken);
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
            String s4BaseUrl,
            boolean s4AllowInsecureHttp,
            String s4Username,
            String s4Password,
            String s4CallbackJwksUri,
            boolean s4CallbackJwtVerifierConfigured,
            String s5WebhookBearerToken,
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

        requireSecret(s5WebhookBearerToken, "S5_WEBHOOK_BEARER_TOKEN");
        requireSecret(neighborStatusBearerToken, "S3_NEIGHBOR_STATUS_BEARER_TOKEN");
        if (s5WebhookBearerToken.equals(neighborStatusBearerToken)) {
            throw new IllegalStateException(
                    "S5_WEBHOOK_BEARER_TOKEN and S3_NEIGHBOR_STATUS_BEARER_TOKEN must be different secrets");
        }

        String transport = s2Transport == null ? "" : s2Transport.trim().toUpperCase(java.util.Locale.ROOT);
        switch (transport) {
            case "KAFKA" -> requireNonBlank(kafkaBootstrapServers, "KAFKA_BOOTSTRAP_SERVERS");
            case "REST" -> {
                requireHttps(s2RestBaseUrl, "S2_REST_BASE_URL");
                requireSecret(s2RestServiceToken, "S2_REST_SERVICE_TOKEN");
            }
            default -> throw new IllegalStateException("S2_TRANSPORT must be KAFKA or REST in production");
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
