package edu.softwarelab.starter.config;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class ProductionDependencyConfigurationValidatorTest {

    private static final String S1_HTTPS = "https://s1.lab.local";
    private static final String S4_HTTPS = "https://risk.lab.local";
    private static final String CALLBACK_JWKS_HTTPS =
            "https://risk.lab.local/.well-known/jwks-s3-callback.json";

    @Test
    void acceptsCompleteHttpsProviderConfiguration() {
        assertDoesNotThrow(() -> ProductionDependencyConfigurationValidator.validate(
                S1_HTTPS, false, S4_HTTPS, false,
                "s3-payment", "secret-from-test-fixture", CALLBACK_JWKS_HTTPS, true));
    }

    @Test
    void rejectsHttpS1Origin() {
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> ProductionDependencyConfigurationValidator.validate(
                        "http://account:8081", false, S4_HTTPS, false,
                        "s3-payment", "secret", CALLBACK_JWKS_HTTPS, true));
        assertTrue(error.getMessage().contains("S1_BASE_URL"));
    }

    @Test
    void rejectsHttpS4Origin() {
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> ProductionDependencyConfigurationValidator.validate(
                        S1_HTTPS, false, "http://risk:8084", false,
                        "s3-payment", "secret", CALLBACK_JWKS_HTTPS, true));
        assertTrue(error.getMessage().contains("S4_RSK_BASE_URL"));
    }

    @Test
    void rejectsDevelopmentOverridesEvenWhenProviderUrlsUseHttps() {
        assertThrows(IllegalStateException.class,
                () -> ProductionDependencyConfigurationValidator.validate(
                        S1_HTTPS, true, S4_HTTPS, false,
                        "s3-payment", "secret", CALLBACK_JWKS_HTTPS, true));
        assertThrows(IllegalStateException.class,
                () -> ProductionDependencyConfigurationValidator.validate(
                        S1_HTTPS, false, S4_HTTPS, true,
                        "s3-payment", "secret", CALLBACK_JWKS_HTTPS, true));
    }

    @Test
    void requiresDedicatedS4ServiceCredentials() {
        assertThrows(IllegalStateException.class,
                () -> ProductionDependencyConfigurationValidator.validate(
                        S1_HTTPS, false, S4_HTTPS, false,
                        "", "", CALLBACK_JWKS_HTTPS, true));
    }

    @Test
    void requiresAConfiguredCallbackJwtVerifier() {
        assertThrows(IllegalStateException.class,
                () -> ProductionDependencyConfigurationValidator.validate(
                        S1_HTTPS, false, S4_HTTPS, false,
                        "s3-payment", "secret", CALLBACK_JWKS_HTTPS, false));
    }

    @Test
    void requiresCallbackSpecificHttpsJwks() {
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> ProductionDependencyConfigurationValidator.validate(
                        S1_HTTPS, false, S4_HTTPS, false,
                        "s3-payment", "secret", "http://risk:8084/.well-known/jwks.json", true));
        assertTrue(error.getMessage().contains("S4_CALLBACK_JWKS_URI"));
    }
}
