package edu.softwarelab.starter.security;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Fail-closed authentication for internal service-to-service HTTP endpoints.
 * Tokens are supplied out-of-band and must be transported over HTTPS.
 */
@Component
public final class ServiceTokenValidator {
    private static final String BEARER_PREFIX = "Bearer ";
    private static final int MAX_AUTHORIZATION_LENGTH = 8192;

    private final byte[] s5WebhookToken;
    private final byte[] neighborStatusToken;
    private final byte[] s6ServiceToken;

    public ServiceTokenValidator(String s5WebhookToken, String neighborStatusToken) {
        this(s5WebhookToken, neighborStatusToken, "");
    }

    @Autowired
    public ServiceTokenValidator(
            @Value("${s5.webhook.bearer-token:}") String s5WebhookToken,
            @Value("${s3.neighbor.status-bearer-token:}") String neighborStatusToken,
            @Value("${s3.s6.service-bearer-token:}") String s6ServiceToken) {
        this.s5WebhookToken = encodeConfiguredToken(s5WebhookToken, "S5_WEBHOOK_BEARER_TOKEN");
        this.neighborStatusToken = encodeConfiguredToken(
                neighborStatusToken, "S3_NEIGHBOR_STATUS_BEARER_TOKEN");
        this.s6ServiceToken = encodeConfiguredToken(
                s6ServiceToken, "S6_TO_S3_SERVICE_TOKEN");
        if (this.s5WebhookToken != null && this.neighborStatusToken != null
                && MessageDigest.isEqual(this.s5WebhookToken, this.neighborStatusToken)) {
            throw new IllegalStateException(
                    "S5_WEBHOOK_BEARER_TOKEN and S3_NEIGHBOR_STATUS_BEARER_TOKEN must be different secrets");
        }
        if (this.s6ServiceToken != null && this.neighborStatusToken != null
                && MessageDigest.isEqual(this.s6ServiceToken, this.neighborStatusToken)) {
            throw new IllegalStateException(
                    "S6_TO_S3_SERVICE_TOKEN and S3_NEIGHBOR_STATUS_BEARER_TOKEN must be different secrets");
        }
        if (this.s6ServiceToken != null && this.s5WebhookToken != null
                && MessageDigest.isEqual(this.s6ServiceToken, this.s5WebhookToken)) {
            throw new IllegalStateException(
                    "S6_TO_S3_SERVICE_TOKEN and S5_WEBHOOK_BEARER_TOKEN must be different secrets");
        }
    }

    public void requireS5WebhookToken(String authorization) {
        requireConfiguredBearer(authorization, s5WebhookToken, "S5 webhook");
    }

    public void requireNeighborStatusToken(String authorization) {
        requireConfiguredBearer(authorization, neighborStatusToken, "neighbor status");
    }

    /** Returns true only when S6_TO_S3_SERVICE_TOKEN is configured and matches in constant time. */
    public boolean matchesS6ServiceToken(String authorization) {
        if (s6ServiceToken == null || authorization == null
                || authorization.length() > MAX_AUTHORIZATION_LENGTH
                || !authorization.regionMatches(true, 0, BEARER_PREFIX, 0, BEARER_PREFIX.length())) {
            return false;
        }
        String supplied = authorization.substring(BEARER_PREFIX.length());
        if (supplied.isEmpty() || supplied.chars().anyMatch(Character::isWhitespace)) {
            return false;
        }
        return MessageDigest.isEqual(s6ServiceToken, supplied.getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] encodeConfiguredToken(String token, String propertyName) {
        if (token == null || token.isBlank()) return null;
        if (token.length() < 32 || token.length() > 4096
                || token.chars().anyMatch(Character::isWhitespace)) {
            throw new IllegalStateException(propertyName
                    + " must contain 32-4096 non-whitespace characters");
        }
        return token.getBytes(StandardCharsets.UTF_8);
    }

    private static void requireConfiguredBearer(String authorization, byte[] expected, String capability) {
        if (expected == null) {
            throw new ServiceTokenConfigurationException(
                    "The " + capability + " service identity is not configured");
        }
        if (authorization == null || authorization.length() > MAX_AUTHORIZATION_LENGTH
                || !authorization.regionMatches(true, 0, BEARER_PREFIX, 0, BEARER_PREFIX.length())) {
            throw new UnauthorizedServiceTokenException();
        }
        String supplied = authorization.substring(BEARER_PREFIX.length());
        if (supplied.isEmpty() || supplied.chars().anyMatch(Character::isWhitespace)) {
            throw new UnauthorizedServiceTokenException();
        }
        byte[] actual = supplied.getBytes(StandardCharsets.UTF_8);
        if (!MessageDigest.isEqual(expected, actual)) {
            throw new UnauthorizedServiceTokenException();
        }
    }

    public static final class UnauthorizedServiceTokenException extends RuntimeException {
        public UnauthorizedServiceTokenException() {
            super("A valid service Bearer token is required");
        }
    }

    public static final class ServiceTokenConfigurationException extends RuntimeException {
        public ServiceTokenConfigurationException(String message) {
            super(message);
        }
    }
}