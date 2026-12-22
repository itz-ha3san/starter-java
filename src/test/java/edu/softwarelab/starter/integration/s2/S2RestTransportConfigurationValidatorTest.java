package edu.softwarelab.starter.integration.s2;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;
import edu.softwarelab.starter.config.S2RestTransportConfigurationValidator;

class S2RestTransportConfigurationValidatorTest {

    @Test
    void kafkaDefaultDoesNotRequireInactiveRestCredential() {
        assertDoesNotThrow(() -> new S2RestTransportConfigurationValidator("KAFKA", ""));
        assertDoesNotThrow(() -> new S2RestTransportConfigurationValidator(null, null));
    }

    @Test
    void restSelectionWithoutServiceTokenDoesNotBlockApplicationStartup() {
        assertDoesNotThrow(() -> new S2RestTransportConfigurationValidator("REST", null));
        assertDoesNotThrow(() -> new S2RestTransportConfigurationValidator("REST", "   "));
    }

    @Test
    void restSelectionRejectsAccidentallyPaddedNonBlankServiceToken() {
        assertThrows(IllegalStateException.class,
                () -> new S2RestTransportConfigurationValidator("REST", " service-token "));
    }

    @Test
    void restSelectionAcceptsAConfiguredServiceToken() {
        assertDoesNotThrow(() -> new S2RestTransportConfigurationValidator(
                "REST", "opaque-test-service-token"));
    }

    @Test
    void unsupportedTransportDoesNotSilentlyFallBackToKafka() {
        assertThrows(IllegalArgumentException.class,
                () -> new S2RestTransportConfigurationValidator("HTTP", "opaque-test-service-token"));
    }
}
