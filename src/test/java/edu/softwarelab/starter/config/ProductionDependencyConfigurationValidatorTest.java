package edu.softwarelab.starter.config;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class ProductionDependencyConfigurationValidatorTest {
    private static final String S1_HTTPS = "https://s1.lab.local";
    private static final String S1_JWKS_HTTPS = "https://s1.lab.local/.well-known/jwks.json";
    private static final String S2_REST_HTTPS = "https://ledger.lab.local";
    private static final String S4_HTTPS = "https://risk.lab.local";
    private static final String CALLBACK_JWKS_HTTPS =
            "https://risk.lab.local/.well-known/jwks-s3-callback.json";

    @Test
    void acceptsCompleteHttpsProviderConfiguration() {
        assertDoesNotThrow(() -> ProductionDependencyConfigurationValidator.validate(
                S1_HTTPS, false, S1_JWKS_HTTPS, S2_REST_HTTPS,
                S4_HTTPS, false, CALLBACK_JWKS_HTTPS));
    }

    @Test
    void allowsMissingOptionalProvidersAndKeysWithoutBlockingStartup() {
        assertDoesNotThrow(() -> ProductionDependencyConfigurationValidator.validate(
                "", false, "", "", "", false, ""));
    }

    @Test
    void validatesEveryConfiguredProviderEndpointAndJwksAsHttps() {
        IllegalStateException s1 = assertThrows(IllegalStateException.class,
                () -> ProductionDependencyConfigurationValidator.validate(
                        "http://account:8081", false, S1_JWKS_HTTPS, S2_REST_HTTPS,
                        S4_HTTPS, false, CALLBACK_JWKS_HTTPS));
        assertTrue(s1.getMessage().contains("S1_BASE_URL"));

        IllegalStateException ownerJwks = assertThrows(IllegalStateException.class,
                () -> ProductionDependencyConfigurationValidator.validate(
                        S1_HTTPS, false, "http://account:8081/.well-known/jwks.json",
                        S2_REST_HTTPS, S4_HTTPS, false, CALLBACK_JWKS_HTTPS));
        assertTrue(ownerJwks.getMessage().contains("S1_OWNER_JWKS_URI"));

        IllegalStateException s2 = assertThrows(IllegalStateException.class,
                () -> ProductionDependencyConfigurationValidator.validate(
                        S1_HTTPS, false, S1_JWKS_HTTPS, "http://ledger:8082",
                        S4_HTTPS, false, CALLBACK_JWKS_HTTPS));
        assertTrue(s2.getMessage().contains("S2_REST_BASE_URL"));

        IllegalStateException s4 = assertThrows(IllegalStateException.class,
                () -> ProductionDependencyConfigurationValidator.validate(
                        S1_HTTPS, false, S1_JWKS_HTTPS, S2_REST_HTTPS,
                        "http://risk:8084", false, CALLBACK_JWKS_HTTPS));
        assertTrue(s4.getMessage().contains("S4_RSK_BASE_URL"));

        IllegalStateException callbackJwks = assertThrows(IllegalStateException.class,
                () -> ProductionDependencyConfigurationValidator.validate(
                        S1_HTTPS, false, S1_JWKS_HTTPS, S2_REST_HTTPS, S4_HTTPS, false,
                        "http://risk:8084/.well-known/jwks.json"));
        assertTrue(callbackJwks.getMessage().contains("S4_CALLBACK_JWKS_URI"));
    }

    @Test
    void rejectsDevelopmentOverridesEvenForHttpsEndpoints() {
        assertThrows(IllegalStateException.class,
                () -> ProductionDependencyConfigurationValidator.validate(
                        S1_HTTPS, true, S1_JWKS_HTTPS, S2_REST_HTTPS,
                        S4_HTTPS, false, CALLBACK_JWKS_HTTPS));
        assertThrows(IllegalStateException.class,
                () -> ProductionDependencyConfigurationValidator.validate(
                        S1_HTTPS, false, S1_JWKS_HTTPS, S2_REST_HTTPS,
                        S4_HTTPS, true, CALLBACK_JWKS_HTTPS));
    }
}
