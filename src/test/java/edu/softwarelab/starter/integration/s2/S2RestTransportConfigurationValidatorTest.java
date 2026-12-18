package edu.softwarelab.starter.integration.s2;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import edu.softwarelab.starter.config.S2RestTransportConfigurationValidator;

class S2RestTransportConfigurationValidatorTest {

    @Test
    void kafkaDefaultDoesNotRequireAnInactiveRestCredential() {
        assertDoesNotThrow(() ->
                new S2RestTransportConfigurationValidator("KAFKA", "", false));
        assertDoesNotThrow(() ->
                new S2RestTransportConfigurationValidator(null, null, false));
    }

    @Test
    void restSelectionFailsFastWhenServiceTokenIsMissing() {
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> new S2RestTransportConfigurationValidator("REST", null, false));

        assertTrue(error.getMessage().contains("S2_REST_SERVICE_TOKEN"));
    }

    @Test
    void restSelectionFailsFastWhenServiceTokenIsBlank() {
        assertThrows(IllegalStateException.class,
                () -> new S2RestTransportConfigurationValidator("REST", "   ", false));
    }

    @Test
    void restSelectionRejectsAccidentallyPaddedServiceToken() {
        assertThrows(IllegalStateException.class,
                () -> new S2RestTransportConfigurationValidator("REST", " service-token ", false));
    }

    @Test
    void restSelectionAcceptsAConfiguredServiceToken() {
        assertDoesNotThrow(() ->
                new S2RestTransportConfigurationValidator("REST", "opaque-test-service-token", false));
    }

    @Test
    void readOnlyReconciliationRequiresTheOpaqueTokenEvenWhenKafkaRemainsTheSagaTransport() {
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> new S2RestTransportConfigurationValidator("KAFKA", "", true));
        assertTrue(error.getMessage().contains("S2_REST_SERVICE_TOKEN"));
    }

    @Test
    void readOnlyReconciliationCanUseTheConfiguredS2ServiceTokenWithKafkaTransport() {
        assertDoesNotThrow(() ->
                new S2RestTransportConfigurationValidator("KAFKA", "opaque-test-service-token", true));
    }

    @Test
    void unsupportedTransportDoesNotSilentlyFallBackToKafka() {
        assertThrows(IllegalArgumentException.class,
                () -> new S2RestTransportConfigurationValidator("HTTP", "opaque-test-service-token", false));
    }
}
