package edu.softwarelab.starter.config;

import java.net.URI;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import edu.softwarelab.starter.integration.s4.S4CallbackJwtVerifier;

/**
 * Startup gate for the explicitly activated production Spring profile.
 *
 * <p>Local Compose and CI use neighbour stubs and must never activate this
 * profile. Production starts only after S1/S4 HTTPS, S4 service credentials,
 * and the dedicated S4 callback JWKS have been supplied by the providers.
 */
@Component
@Profile("production")
public final class ProductionDependencyConfigurationValidator {

    public ProductionDependencyConfigurationValidator(
            @Value("${s1.base-url}") String s1BaseUrl,
            @Value("${s1.allow-insecure-http:false}") boolean s1AllowInsecureHttp,
            @Value("${s4.rsk.base-url}") String s4BaseUrl,
            @Value("${s4.rsk.allow-insecure-http:false}") boolean s4AllowInsecureHttp,
            @Value("${s4.rsk.username:}") String s4Username,
            @Value("${s4.rsk.password:}") String s4Password,
            @Value("${s4.callback.jwks-uri:}") String s4CallbackJwksUri,
            S4CallbackJwtVerifier s4CallbackJwtVerifier) {
        validate(s1BaseUrl, s1AllowInsecureHttp,
                s4BaseUrl, s4AllowInsecureHttp,
                s4Username, s4Password, s4CallbackJwksUri,
                s4CallbackJwtVerifier.isConfigured());
    }

    static void validate(String s1BaseUrl,
                         boolean s1AllowInsecureHttp,
                         String s4BaseUrl,
                         boolean s4AllowInsecureHttp,
                         String s4Username,
                         String s4Password,
                         String s4CallbackJwksUri,
                         boolean s4CallbackJwtConfigured) {
        requireHttpsOrigin(s1BaseUrl, "S1_BASE_URL");
        if (s1AllowInsecureHttp) {
            throw new IllegalStateException(
                    "Production must not enable S1_ALLOW_INSECURE_HTTP");
        }

        requireHttpsOrigin(s4BaseUrl, "S4_RSK_BASE_URL");
        if (s4AllowInsecureHttp) {
            throw new IllegalStateException(
                    "Production must not enable S4_RSK_ALLOW_INSECURE_HTTP");
        }

        if (s4Username == null || s4Username.isBlank()
                || s4Password == null || s4Password.isBlank()) {
            throw new IllegalStateException(
                    "Production requires S4_RSK_USERNAME and S4_RSK_PASSWORD from the secret manager");
        }

        requireHttpsOrigin(s4CallbackJwksUri, "S4_CALLBACK_JWKS_URI");
        if (!s4CallbackJwtConfigured) {
            throw new IllegalStateException(
                    "Production requires a complete S4 callback JWT verifier configuration");
        }
    }

    private static void requireHttpsOrigin(String value, String propertyName) {
        final URI uri;
        try {
            uri = value == null ? null : URI.create(value);
        } catch (IllegalArgumentException ex) {
            throw new IllegalStateException(propertyName + " must be a valid HTTPS origin", ex);
        }
        if (uri == null || !"https".equalsIgnoreCase(uri.getScheme())
                || uri.getHost() == null || uri.getUserInfo() != null
                || uri.getFragment() != null || uri.getQuery() != null) {
            throw new IllegalStateException(
                    propertyName + " must be an absolute HTTPS URL without credentials, query, or fragment");
        }
    }
}
