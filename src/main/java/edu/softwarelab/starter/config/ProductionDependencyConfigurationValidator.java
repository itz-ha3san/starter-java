package edu.softwarelab.starter.config;

import java.net.URI;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/**
 * Validates transport security for optional downstream integrations in production.
 * Provider availability and credentials are capability-level concerns, not
 * prerequisites for starting the S3 process.
 */
@Component
@Profile("production")
public final class ProductionDependencyConfigurationValidator {

    public ProductionDependencyConfigurationValidator(
            @Value("${s1.base-url:}") String s1BaseUrl,
            @Value("${s1.allow-insecure-http:false}") boolean s1AllowInsecureHttp,
            @Value("${s1.owner-jwt.jwks-uri:}") String s1OwnerJwksUri,
            @Value("${s2.rest.base-url:}") String s2RestBaseUrl,
            @Value("${s4.rsk.base-url:}") String s4BaseUrl,
            @Value("${s4.rsk.allow-insecure-http:false}") boolean s4AllowInsecureHttp,
            @Value("${s4.callback.jwks-uri:}") String s4CallbackJwksUri) {
        validate(s1BaseUrl, s1AllowInsecureHttp, s1OwnerJwksUri, s2RestBaseUrl,
                s4BaseUrl, s4AllowInsecureHttp, s4CallbackJwksUri);
    }

    static void validate(String s1BaseUrl, boolean s1AllowInsecureHttp,
                         String s1OwnerJwksUri, String s2RestBaseUrl,
                         String s4BaseUrl, boolean s4AllowInsecureHttp,
                         String s4CallbackJwksUri) {
        if (s1AllowInsecureHttp) {
            throw new IllegalStateException(
                    "Production must not enable S1_ALLOW_INSECURE_HTTP");
        }
        if (s4AllowInsecureHttp) {
            throw new IllegalStateException(
                    "Production must not enable S4_RSK_ALLOW_INSECURE_HTTP");
        }
        requireHttpsWhenConfigured(s1BaseUrl, "S1_BASE_URL");
        requireHttpsWhenConfigured(s1OwnerJwksUri, "S1_OWNER_JWKS_URI");
        requireHttpsWhenConfigured(s2RestBaseUrl, "S2_REST_BASE_URL");
        requireHttpsWhenConfigured(s4BaseUrl, "S4_RSK_BASE_URL");
        requireHttpsWhenConfigured(s4CallbackJwksUri, "S4_CALLBACK_JWKS_URI");
    }

    private static void requireHttpsWhenConfigured(String value, String propertyName) {
        if (value == null || value.isBlank()) {
            return;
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
}
