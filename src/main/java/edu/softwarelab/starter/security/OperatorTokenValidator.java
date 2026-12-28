package edu.softwarelab.starter.security;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

import edu.softwarelab.starter.security.ServiceTokenValidator.ServiceTokenConfigurationException;
import edu.softwarelab.starter.security.ServiceTokenValidator.UnauthorizedServiceTokenException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Fail-closed Bearer token validator for operator review endpoints.
 * Requires a dedicated high-entropy secret supplied via {@code S3_OPERATOR_BEARER_TOKEN}.
 */
@Component
public final class OperatorTokenValidator {

    private static final String BEARER_PREFIX = "Bearer ";
    private static final int MAX_AUTHORIZATION_LENGTH = 8192;

    private final byte[] operatorToken;

    public OperatorTokenValidator(
            @Value("${s3.operator.bearer-token:${S3_OPERATOR_BEARER_TOKEN:}}") String operatorToken) {
        this.operatorToken = encodeConfiguredToken(operatorToken);
    }

    public void requireOperatorToken(String authorization) {
        if (operatorToken == null) {
            throw new ServiceTokenConfigurationException("The operator review identity is not configured");
        }
        if (authorization == null || authorization.length() > MAX_AUTHORIZATION_LENGTH
                || !authorization.regionMatches(true, 0, BEARER_PREFIX, 0, BEARER_PREFIX.length())) {
            throw new UnauthorizedServiceTokenException();
        }
        String supplied = authorization.substring(BEARER_PREFIX.length());
        if (supplied.isEmpty() || supplied.chars().anyMatch(Character::isWhitespace)) {
            throw new UnauthorizedServiceTokenException();
        }
        if (!MessageDigest.isEqual(operatorToken, supplied.getBytes(StandardCharsets.UTF_8))) {
            throw new UnauthorizedServiceTokenException();
        }
    }

    private static byte[] encodeConfiguredToken(String token) {
        if (token == null || token.isBlank()) {
            return null;
        }
        if (token.length() < 32 || token.length() > 4096
                || token.chars().anyMatch(Character::isWhitespace)) {
            throw new IllegalStateException(
                    "S3_OPERATOR_BEARER_TOKEN must contain 32-4096 non-whitespace characters");
        }
        return token.getBytes(StandardCharsets.UTF_8);
    }
}
