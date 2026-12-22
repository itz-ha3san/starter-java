package edu.softwarelab.starter.security;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

class ServiceTokenValidatorTest {
    private static final String S5_TOKEN = "s5-webhook-service-token-for-tests-012345";
    private static final String NEIGHBOR_TOKEN = "neighbor-status-service-token-tests-123456";

    @Test
    void acceptsOnlyTheConfiguredTokenForItsOwnCapability() {
        ServiceTokenValidator validator = new ServiceTokenValidator(S5_TOKEN, NEIGHBOR_TOKEN);

        assertDoesNotThrow(() -> validator.requireS5WebhookToken("Bearer " + S5_TOKEN));
        assertDoesNotThrow(() -> validator.requireS5WebhookToken("bearer " + S5_TOKEN));
        assertDoesNotThrow(() -> validator.requireS5WebhookToken("BEARER " + S5_TOKEN));
        assertDoesNotThrow(() -> validator.requireNeighborStatusToken("Bearer " + NEIGHBOR_TOKEN));
        assertThrows(ServiceTokenValidator.UnauthorizedServiceTokenException.class,
                () -> validator.requireS5WebhookToken("Bearer " + NEIGHBOR_TOKEN));
        assertThrows(ServiceTokenValidator.UnauthorizedServiceTokenException.class,
                () -> validator.requireNeighborStatusToken("Bearer " + S5_TOKEN));
    }

    @Test
    void rejectsMissingMalformedWhitespacePaddedAndOversizedAuthorizationHeaders() {
        ServiceTokenValidator validator = new ServiceTokenValidator(S5_TOKEN, NEIGHBOR_TOKEN);

        assertThrows(ServiceTokenValidator.UnauthorizedServiceTokenException.class,
                () -> validator.requireS5WebhookToken(null));
        assertThrows(ServiceTokenValidator.UnauthorizedServiceTokenException.class,
                () -> validator.requireS5WebhookToken(S5_TOKEN));
        assertThrows(ServiceTokenValidator.UnauthorizedServiceTokenException.class,
                () -> validator.requireS5WebhookToken("Bearer  " + S5_TOKEN));
        assertThrows(ServiceTokenValidator.UnauthorizedServiceTokenException.class,
                () -> validator.requireS5WebhookToken("Bearer " + S5_TOKEN + " "));
        assertThrows(ServiceTokenValidator.UnauthorizedServiceTokenException.class,
                () -> validator.requireS5WebhookToken("Bearer " + "x".repeat(9000)));
    }

    @Test
    void missingCapabilitySecretFailsClosedInsteadOfDisablingAuthentication() {
        ServiceTokenValidator validator = new ServiceTokenValidator("", NEIGHBOR_TOKEN);

        assertThrows(ServiceTokenValidator.ServiceTokenConfigurationException.class,
                () -> validator.requireS5WebhookToken("Bearer " + S5_TOKEN));
        assertDoesNotThrow(() -> validator.requireNeighborStatusToken("Bearer " + NEIGHBOR_TOKEN));
    }

    @Test
    void requiresDifferentSecretsForDifferentInternalCapabilities() {
        assertThrows(IllegalStateException.class,
                () -> new ServiceTokenValidator(S5_TOKEN, S5_TOKEN));
    }

    @Test
    void refusesWeakOrWhitespacePaddedConfiguredSecrets() {
        assertThrows(IllegalStateException.class,
                () -> new ServiceTokenValidator("short", NEIGHBOR_TOKEN));
        assertThrows(IllegalStateException.class,
                () -> new ServiceTokenValidator(S5_TOKEN, " " + NEIGHBOR_TOKEN));
    }
}
