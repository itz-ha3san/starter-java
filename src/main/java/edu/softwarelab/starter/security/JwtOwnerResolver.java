package edu.softwarelab.starter.security;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.Optional;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.beans.factory.annotation.Autowired;

/** Strict HS256 verifier for the S1-issued JWT used by S3 owner-scoped APIs. */
@Component
public class JwtOwnerResolver implements OwnerResolver {
    private static final int MAX_TOKEN_LENGTH = 8192;
    private static final int MIN_SECRET_BYTES = 32;
    private static final int SIGNATURE_BYTES = 32;

    private final ObjectMapper objectMapper;
    private final boolean enabled;
    private final String secret;
    private final String ownerClaim;
    private final Clock clock;

    @Autowired
    public JwtOwnerResolver(ObjectMapper objectMapper,
                            @Value("${s3.auth.enabled:false}") boolean enabled,
                            @Value("${s3.auth.jwt-secret:}") String secret,
                            @Value("${s3.auth.owner-claim:}") String ownerClaim) {
        this(objectMapper, enabled, secret, ownerClaim, Clock.systemUTC());
    }

    JwtOwnerResolver(ObjectMapper objectMapper, boolean enabled, String secret,
                     String ownerClaim, Clock clock) {
        this.objectMapper = objectMapper;
        this.enabled = enabled;
        this.secret = secret == null ? "" : secret;
        this.ownerClaim = ownerClaim == null ? "" : ownerClaim;
        this.clock = clock;
    }

    @Override public boolean isEnabled() { return enabled; }

    public boolean isConfigured() {
        return secret.getBytes(StandardCharsets.UTF_8).length >= MIN_SECRET_BYTES
                && !ownerClaim.isBlank();
    }

    /**
     * Returns empty only when disabled. In enabled mode, missing/invalid JWTs
     * fail with 401-mappable AuthenticationException; invalid server settings
     * fail closed with ConfigurationException.
     */
    @Override
    public Optional<UUID> resolveOwnerId(String authorizationHeader) {
        if (!enabled) return Optional.empty();
        if (!isConfigured()) throw new ConfigurationException();

        String token = extractBearer(authorizationHeader);
        String[] parts = token.split("\\.", -1);
        if (parts.length != 3 || parts[0].isBlank() || parts[1].isBlank() || parts[2].isBlank()) {
            throw new AuthenticationException();
        }

        try {
            JsonNode header = readSegment(parts[0]);
            if (!header.isObject() || !"HS256".equals(header.path("alg").asText())
                    || (header.has("typ") && !"JWT".equalsIgnoreCase(header.path("typ").asText()))
                    || header.has("crit")) {
                throw new AuthenticationException();
            }

            byte[] supplied = Base64.getUrlDecoder().decode(parts[2]);
            if (supplied.length != SIGNATURE_BYTES
                    || !MessageDigest.isEqual(hmac(parts[0] + "." + parts[1]), supplied)) {
                throw new AuthenticationException();
            }

            JsonNode claims = readSegment(parts[1]);
            if (!claims.isObject() || !validTime(claims.path("exp"), true)
                    || (claims.has("nbf") && !validTime(claims.path("nbf"), false))) {
                throw new AuthenticationException();
            }

            JsonNode owner = claims.path(ownerClaim);
            if (!owner.isTextual() || owner.asText().isBlank()) throw new AuthenticationException();
            String rawId = owner.asText();
            UUID ownerId;
            try {
                ownerId = UUID.fromString(rawId);
            } catch (IllegalArgumentException ex) {
                throw new AuthenticationException();
            }
            if (!ownerId.toString().equalsIgnoreCase(rawId)) throw new AuthenticationException();
            return Optional.of(ownerId);
        } catch (AuthenticationException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new AuthenticationException();
        }
    }

    private String extractBearer(String value) {
        if (value == null || !value.regionMatches(true, 0, "Bearer ", 0, 7)) {
            throw new AuthenticationException();
        }
        String token = value.substring(7).trim();
        if (token.isEmpty() || token.length() > MAX_TOKEN_LENGTH
                || token.chars().anyMatch(Character::isWhitespace)) {
            throw new AuthenticationException();
        }
        return token;
    }

    private JsonNode readSegment(String value) throws Exception {
        JsonNode node = objectMapper.readTree(Base64.getUrlDecoder().decode(value));
        if (node == null) throw new AuthenticationException();
        return node;
    }

    private boolean validTime(JsonNode node, boolean expiry) {
        if (!node.isIntegralNumber() || !node.canConvertToLong()) return false;
        long timestamp = node.asLong();
        long now = Instant.now(clock).getEpochSecond();
        return expiry == (timestamp > now);
    }

    private byte[] hmac(String signingInput) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return mac.doFinal(signingInput.getBytes(StandardCharsets.US_ASCII));
    }
}
