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
                new S2RestTransportConfigurationValidator("KAFKA", ""));
        assertDoesNotThrow(() ->
                new S2RestTransportConfigurationValidator(null, null));
    }

    @Test
    void restSelectionFailsFastWhenServiceTokenIsMissing() {
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> new S2RestTransportConfigurationValidator("REST", null));

        assertTrue(error.getMessage().contains("S2_REST_SERVICE_TOKEN"));
    }

    @Test
    void restSelectionFailsFastWhenServiceTokenIsBlank() {
        assertThrows(IllegalStateException.class,
                () -> new S2RestTransportConfigurationValidator("REST", "   "));
    }

    @Test
    void restSelectionRejectsAccidentallyPaddedServiceToken() {
        assertThrows(IllegalStateException.class,
                () -> new S2RestTransportConfigurationValidator("REST", " service-token "));
    }

    @Test
    void restSelectionAcceptsAConfiguredServiceToken() {
        assertDoesNotThrow(() ->
                new S2RestTransportConfigurationValidator("REST", "opaque-test-service-token"));
    }

    @Test
    void unsupportedTransportDoesNotSilentlyFallBackToKafka() {
        assertThrows(IllegalArgumentException.class,
                () -> new S2RestTransportConfigurationValidator("HTTP", "opaque-test-service-token"));
    }
}
