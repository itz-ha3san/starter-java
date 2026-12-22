package edu.softwarelab.starter.security;

import java.nio.charset.StandardCharsets;
import java.security.PublicKey;
import java.security.Signature;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.Optional;
import java.util.UUID;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import edu.softwarelab.starter.integration.s1.S1JwksClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Strict RS256 verifier for S1-issued Owner JWTs, using S1's pinned JWKS. */
@Component
public class JwtOwnerResolver implements OwnerResolver {
    private static final int MAX_TOKEN_LENGTH = 8192;
    private static final long MAX_TOKEN_LIFETIME_SECONDS = 300;

    private final ObjectMapper objectMapper;
    private final OwnerSigningKeyProvider signingKeyProvider;
    private final boolean enabled;
    private final String issuer;
    private final String audience;
    private final long clockSkewSeconds;
    private final Clock clock;

    @Autowired
    public JwtOwnerResolver(ObjectMapper objectMapper,
                            edu.softwarelab.starter.integration.s1.S1JwksClient signingKeyProvider,
                            @Value("${s3.auth.enabled:false}") boolean enabled,
                            @Value("${s1.owner-jwt.issuer:labbank-s1-acc}") String issuer,
                            @Value("${s1.owner-jwt.audience:labbank-s3-pay}") String audience,
                            @Value("${s1.owner-jwt.clock-skew-seconds:30}") long clockSkewSeconds) {
        this(objectMapper, signingKeyProvider, enabled, issuer, audience,
                clockSkewSeconds, Clock.systemUTC());
    }

    JwtOwnerResolver(ObjectMapper objectMapper, OwnerSigningKeyProvider signingKeyProvider,
                     boolean enabled, String issuer, String audience,
                     long clockSkewSeconds, Clock clock) {
        this.objectMapper = objectMapper;
        this.signingKeyProvider = signingKeyProvider;
        this.enabled = enabled;
        this.issuer = issuer == null ? "" : issuer;
        this.audience = audience == null ? "" : audience;
        this.clockSkewSeconds = clockSkewSeconds;
        this.clock = clock;
    }

    @Override public boolean isEnabled() { return enabled; }

    public boolean isConfigured() {
        return signingKeyProvider != null && !issuer.isBlank() && !audience.isBlank()
                && clockSkewSeconds >= 0 && clockSkewSeconds <= 30;
    }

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
            if (header == null || !header.isObject()
                    || !"RS256".equals(header.path("alg").asText())
                    || !"JWT".equalsIgnoreCase(header.path("typ").asText())
                    || header.has("crit") || header.has("jku")
                    || header.has("x5u") || header.has("jwk")) {
                throw new AuthenticationException();
            }

            String kid = header.path("kid").asText();
            if (kid.isBlank() || kid.length() > 128) throw new AuthenticationException();

            // The verification key is resolved only from the pinned S1 JWKS URI.
            PublicKey publicKey = signingKeyProvider.findSigningKey(kid);
            if (publicKey == null) throw new AuthenticationException();

            byte[] signatureBytes = Base64.getUrlDecoder().decode(parts[2]);
            Signature verifier = Signature.getInstance("SHA256withRSA");
            verifier.initVerify(publicKey);
            verifier.update((parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII));
            if (!verifier.verify(signatureBytes)) throw new AuthenticationException();

            JsonNode claims = readSegment(parts[1]);
            if (claims == null || !claims.isObject()
                    || !issuer.equals(claims.path("iss").asText())
                    || !hasAudience(claims.path("aud"))
                    || !"s3_owner".equals(claims.path("token_use").asText())) {
                throw new AuthenticationException();
            }

            JsonNode ownerClaim = claims.path("owner_id");
            JsonNode subjectClaim = claims.path("sub");
            if (!ownerClaim.isTextual() || !subjectClaim.isTextual()
                    || ownerClaim.asText().isBlank()
                    || !ownerClaim.asText().equals(subjectClaim.asText())) {
                throw new AuthenticationException();
            }
            UUID ownerId = parseCanonicalUuid(ownerClaim.asText());
            parseCanonicalUuid(claims.path("jti").asText());

            long now = Instant.now(clock).getEpochSecond();
            long issuedAt = numericDate(claims.path("iat"));
            long expiresAt = numericDate(claims.path("exp"));
            if (issuedAt < 0 || expiresAt <= issuedAt
                    || issuedAt > now + clockSkewSeconds
                    || expiresAt <= now - clockSkewSeconds
                    || expiresAt - issuedAt > MAX_TOKEN_LIFETIME_SECONDS) {
                throw new AuthenticationException();
            }

            if (claims.has("nbf")) {
                long notBefore = numericDate(claims.path("nbf"));
                if (notBefore < 0 || notBefore > now + clockSkewSeconds
                        || notBefore > expiresAt) {
                    throw new AuthenticationException();
                }
            }
            return Optional.of(ownerId);
        } catch (AuthenticationException ex) {
            throw ex;
        } catch (S1JwksClient.JwksUnavailableException ex) {
            // Key-discovery failures are service outages, never a caller 401.
            throw ex;
        } catch (S1JwksClient.JwksConfigurationException ex) {
            throw new ConfigurationException();
        } catch (Exception ex) {
            throw new AuthenticationException();
        }
    }

    private boolean hasAudience(JsonNode aud) {
        if (aud.isTextual()) return audience.equals(aud.asText());
        if (aud.isArray() && aud.size() == 1) {
            JsonNode value = aud.get(0);
            return value.isTextual() && audience.equals(value.asText());
        }
        return false;
    }

    private static long numericDate(JsonNode node) {
        if (!node.isIntegralNumber() || !node.canConvertToLong()) {
            throw new AuthenticationException();
        }
        return node.asLong();
    }

    private static UUID parseCanonicalUuid(String value) {
        try {
            UUID id = UUID.fromString(value);
            if (!id.toString().equals(value)) throw new AuthenticationException();
            return id;
        } catch (IllegalArgumentException ex) {
            throw new AuthenticationException();
        }
    }

    private JsonNode readSegment(String value) throws Exception {
        byte[] decoded = Base64.getUrlDecoder().decode(value);
        return objectMapper.reader()
                .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                .readTree(decoded);
    }

    private String extractBearer(String value) {
        if (value == null || !value.regionMatches(true, 0, "Bearer ", 0, 7)) {
            throw new AuthenticationException();
        }
        // RFC 6750 credentials are exact; trailing whitespace must not be
        // silently accepted (consistent with S1CustomerIdentityResolver and
        // S4CallbackAuthenticationFilter).
        String token = value.substring(7);
        if (token.isBlank() || token.length() > MAX_TOKEN_LENGTH
                || token.chars().anyMatch(Character::isWhitespace)) {
            throw new AuthenticationException();
        }
        return token;
    }
}
