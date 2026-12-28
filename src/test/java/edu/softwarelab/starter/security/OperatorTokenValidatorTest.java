package edu.softwarelab.starter.security;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import edu.softwarelab.starter.security.ServiceTokenValidator.ServiceTokenConfigurationException;
import edu.softwarelab.starter.security.ServiceTokenValidator.UnauthorizedServiceTokenException;
import org.junit.jupiter.api.Test;

class OperatorTokenValidatorTest {

    private static final String VALID_TOKEN = "op-secret-token-with-sufficient-entropy-123456";

    @Test
    void acceptsExactBearerTokenAndFailsClosedOtherwise() {
        OperatorTokenValidator validator = new OperatorTokenValidator(VALID_TOKEN);

        assertDoesNotThrow(() -> validator.requireOperatorToken("Bearer " + VALID_TOKEN));
        assertThrows(UnauthorizedServiceTokenException.class, () -> validator.requireOperatorToken(null));
        assertThrows(UnauthorizedServiceTokenException.class, () -> validator.requireOperatorToken("Bearer wrong-token"));
        assertThrows(UnauthorizedServiceTokenException.class, () -> validator.requireOperatorToken("Basic " + VALID_TOKEN));
        assertThrows(UnauthorizedServiceTokenException.class, () -> validator.requireOperatorToken("Bearer " + VALID_TOKEN + " "));
    }

    @Test
    void failsClosedWhenUnconfigured() {
        OperatorTokenValidator validator = new OperatorTokenValidator("");
        assertThrows(ServiceTokenConfigurationException.class,
                () -> validator.requireOperatorToken("Bearer " + VALID_TOKEN));
    }

    @Test
    void rejectsShortOrWhitespaceConfiguredToken() {
        assertThrows(IllegalStateException.class, () -> new OperatorTokenValidator("too-short"));
        assertThrows(IllegalStateException.class,
                () -> new OperatorTokenValidator("contains whitespace and is long enough 1234567890"));
    }
}
