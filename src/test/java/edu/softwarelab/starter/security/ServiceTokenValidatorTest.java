package edu.softwarelab.starter.security;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

class ServiceTokenValidatorTest {
    private static final String NEIGHBOR_TOKEN = "neighbor-status-service-token-tests-123456";
    private static final String S6_TOKEN = "s6-reconciliation-test-token-0123456789abcdef";

    @Test
    void acceptsOnlyTheConfiguredTokenForItsOwnCapability() {
        ServiceTokenValidator validator = new ServiceTokenValidator(NEIGHBOR_TOKEN, S6_TOKEN);

        assertDoesNotThrow(() -> validator.requireNeighborStatusToken("Bearer " + NEIGHBOR_TOKEN));
        assertDoesNotThrow(() -> validator.requireNeighborStatusToken("bearer " + NEIGHBOR_TOKEN));
        assertDoesNotThrow(() -> validator.requireNeighborStatusToken("BEARER " + NEIGHBOR_TOKEN));
        assertThrows(ServiceTokenValidator.UnauthorizedServiceTokenException.class,
                () -> validator.requireNeighborStatusToken("Bearer " + S6_TOKEN));
    }

    @Test
    void rejectsMissingMalformedWhitespacePaddedAndOversizedAuthorizationHeaders() {
        ServiceTokenValidator validator = new ServiceTokenValidator(NEIGHBOR_TOKEN, S6_TOKEN);

        assertThrows(ServiceTokenValidator.UnauthorizedServiceTokenException.class,
                () -> validator.requireNeighborStatusToken(null));
        assertThrows(ServiceTokenValidator.UnauthorizedServiceTokenException.class,
                () -> validator.requireNeighborStatusToken(NEIGHBOR_TOKEN));
        assertThrows(ServiceTokenValidator.UnauthorizedServiceTokenException.class,
                () -> validator.requireNeighborStatusToken("Bearer  " + NEIGHBOR_TOKEN));
        assertThrows(ServiceTokenValidator.UnauthorizedServiceTokenException.class,
                () -> validator.requireNeighborStatusToken("Bearer " + NEIGHBOR_TOKEN + " "));
        assertThrows(ServiceTokenValidator.UnauthorizedServiceTokenException.class,
                () -> validator.requireNeighborStatusToken("Bearer " + "x".repeat(9000)));
    }

    @Test
    void missingCapabilitySecretFailsClosedInsteadOfDisablingAuthentication() {
        ServiceTokenValidator validator = new ServiceTokenValidator("", S6_TOKEN);

        assertThrows(ServiceTokenValidator.ServiceTokenConfigurationException.class,
                () -> validator.requireNeighborStatusToken("Bearer " + NEIGHBOR_TOKEN));
        assertTrue(validator.matchesS6ServiceToken("Bearer " + S6_TOKEN));
    }

    @Test
    void requiresDifferentSecretsForDifferentInternalCapabilities() {
        assertThrows(IllegalStateException.class,
                () -> new ServiceTokenValidator(NEIGHBOR_TOKEN, NEIGHBOR_TOKEN));
    }

    @Test
    void refusesWeakOrWhitespacePaddedConfiguredSecrets() {
        assertThrows(IllegalStateException.class,
                () -> new ServiceTokenValidator("short", S6_TOKEN));
        assertThrows(IllegalStateException.class,
                () -> new ServiceTokenValidator(" " + NEIGHBOR_TOKEN, S6_TOKEN));
    }

    @Test
    void matchesOnlyDedicatedS6ServiceTokenInConstantTime() {
        ServiceTokenValidator validator = new ServiceTokenValidator(NEIGHBOR_TOKEN, S6_TOKEN);

        assertTrue(validator.matchesS6ServiceToken("Bearer " + S6_TOKEN));
        assertTrue(validator.matchesS6ServiceToken("bearer " + S6_TOKEN));
        assertFalse(validator.matchesS6ServiceToken("Bearer " + NEIGHBOR_TOKEN));
        assertFalse(validator.matchesS6ServiceToken(null));
        assertFalse(validator.matchesS6ServiceToken("Bearer " + S6_TOKEN + " "));
    }
}
