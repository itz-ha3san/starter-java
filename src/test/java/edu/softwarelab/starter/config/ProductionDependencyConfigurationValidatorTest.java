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
                S1_HTTPS, false, S4_HTTPS, false, CALLBACK_JWKS_HTTPS));
    }

    @Test
    void allowsMissingOptionalProvidersWithoutBlockingStartup() {
        assertDoesNotThrow(() -> ProductionDependencyConfigurationValidator.validate(
                "", false, "", false, ""));
    }

    @Test
    void validatesConfiguredProviderEndpointsAsHttps() {
        IllegalStateException s1 = assertThrows(IllegalStateException.class,
                () -> ProductionDependencyConfigurationValidator.validate(
                        "http://account:8081", false, S4_HTTPS, false, CALLBACK_JWKS_HTTPS));
        assertTrue(s1.getMessage().contains("S1_BASE_URL"));

        IllegalStateException s4 = assertThrows(IllegalStateException.class,
                () -> ProductionDependencyConfigurationValidator.validate(
                        S1_HTTPS, false, "http://risk:8084", false, CALLBACK_JWKS_HTTPS));
        assertTrue(s4.getMessage().contains("S4_RSK_BASE_URL"));

        IllegalStateException jwks = assertThrows(IllegalStateException.class,
                () -> ProductionDependencyConfigurationValidator.validate(
                        S1_HTTPS, false, S4_HTTPS, false,
                        "http://risk:8084/.well-known/jwks.json"));
        assertTrue(jwks.getMessage().contains("S4_CALLBACK_JWKS_URI"));
    }

    @Test
    void rejectsDevelopmentOverridesEvenForHttpsEndpoints() {
        assertThrows(IllegalStateException.class,
                () -> ProductionDependencyConfigurationValidator.validate(
                        S1_HTTPS, true, S4_HTTPS, false, CALLBACK_JWKS_HTTPS));
        assertThrows(IllegalStateException.class,
                () -> ProductionDependencyConfigurationValidator.validate(
                        S1_HTTPS, false, S4_HTTPS, true, CALLBACK_JWKS_HTTPS));
    }
}
