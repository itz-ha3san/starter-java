package edu.softwarelab.starter.security;

import java.util.UUID;

import edu.softwarelab.starter.integration.s1.S1AccountClient;
import org.springframework.stereotype.Component;

/**
 * Resolves the customer identity from S1 for every authenticated S3 request.
 *
 * <p>S3 deliberately does not decode or verify S1's HS256 token. S1 remains the
 * sole authority for signature, expiry, token version, account status and role.
 * The raw token is returned only for the duration of a create-transfer request
 * so it can be forwarded to S1 transfer-check; it is never persisted or logged.
 */
@Component
public final class S1CustomerIdentityResolver {
    private static final int MAX_TOKEN_LENGTH = 8192;

    private final S1AccountClient s1AccountClient;

    public S1CustomerIdentityResolver(S1AccountClient s1AccountClient) {
        this.s1AccountClient = s1AccountClient;
    }

    public AuthenticatedCustomer authenticate(String authorizationHeader, String correlationId) {
        String token = extractBearer(authorizationHeader);
        UUID userId = s1AccountClient.getCurrentUserId(token, correlationId);
        return new AuthenticatedCustomer(userId, token);
    }

    private static String extractBearer(String value) {
        if (value == null || !value.regionMatches(true, 0, "Bearer ", 0, 7)) {
            throw new AuthenticationException();
        }
        String token = value.substring(7);
        if (token.isBlank() || token.length() > MAX_TOKEN_LENGTH
                || token.chars().anyMatch(Character::isWhitespace)) {
            throw new AuthenticationException();
        }
        return token;
    }

    /** Request-scoped values only; callers must not retain this object. */
    public record AuthenticatedCustomer(UUID userId, String accessToken) {
        public AuthenticatedCustomer {
            if (userId == null || accessToken == null || accessToken.isBlank()) {
                throw new IllegalArgumentException("Authenticated customer identity is incomplete");
            }
        }
    }

    public static final class AuthenticationException extends RuntimeException {
        private static final long serialVersionUID = 1L;
        public AuthenticationException() {
            super("S1 customer authentication failed");
        }
    }
}
