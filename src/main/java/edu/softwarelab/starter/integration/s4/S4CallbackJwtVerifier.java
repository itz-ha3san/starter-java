package edu.softwarelab.starter.integration.s4;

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
import edu.softwarelab.starter.security.CachedRemoteJwksKeyStore;
import edu.softwarelab.starter.security.OwnerSigningKeyProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Strict RS256 verifier for S4's dedicated human-review callback identity.
 * Its issuer, audience, subject, token_use and JWKS are independent of S1
 * Owner JWTs and of S3's outbound S4 service-account token.
 */
@Component
public class S4CallbackJwtVerifier {
    private static final int MAX_TOKEN_LENGTH = 8192;
    private static final long MAX_TOKEN_LIFETIME_SECONDS = 300;
    private static final String TOKEN_USE = "s4_review_callback";

    private final ObjectMapper objectMapper;
    private final OwnerSigningKeyProvider signingKeyProvider;
    private final boolean jwksConfigured;
    private final String issuer;
    private final String audience;
    private final String subject;
    private final long clockSkewSeconds;
    private final Clock clock;

    @Autowired
    public S4CallbackJwtVerifier(
            ObjectMapper objectMapper,
            S4CallbackJwksClient jwksClient,
            @Value("${s4.callback.jwt-issuer:labbank-s4-rsk}") String issuer,
            @Value("${s4.callback.jwt-audience:labbank-s3-pay-callback}") String audience,
            @Value("${s4.callback.jwt-subject:s4-review-service}") String subject,
            @Value("${s4.callback.jwt-clock-skew-seconds:30}") long clockSkewSeconds) {
        this(objectMapper, jwksClient, jwksClient.isConfigured(),
                issuer, audience, subject, clockSkewSeconds, Clock.systemUTC());
    }

    S4CallbackJwtVerifier(ObjectMapper objectMapper,
                          OwnerSigningKeyProvider signingKeyProvider,
                          boolean jwksConfigured,
                          String issuer,
                          String audience,
                          String subject,
                          long clockSkewSeconds,
                          Clock clock) {
        this.objectMapper = objectMapper;
        this.signingKeyProvider = signingKeyProvider;
        this.jwksConfigured = jwksConfigured;
        this.issuer = issuer == null ? "" : issuer;
        this.audience = audience == null ? "" : audience;
        this.subject = subject == null ? "" : subject;
        this.clockSkewSeconds = clockSkewSeconds;
        this.clock = clock;
    }

    public boolean isConfigured() {
        return jwksConfigured && signingKeyProvider != null
                && !issuer.isBlank() && !audience.isBlank() && !subject.isBlank()
                && clockSkewSeconds >= 0 && clockSkewSeconds <= 30;
    }

    public void verify(String compactJwt) {
        if (!isConfigured()) {
            throw new ConfigurationException();
        }
        if (compactJwt == null || compactJwt.isBlank()
                || compactJwt.length() > MAX_TOKEN_LENGTH) {
            throw new VerificationException("Missing or oversized Bearer token");
        }

        String[] parts = compactJwt.split("\\.", -1);
        if (parts.length != 3 || parts[0].isBlank()
                || parts[1].isBlank() || parts[2].isBlank()) {
            throw new VerificationException("Malformed compact JWT");
        }

        try {
            JsonNode header = readSegment(parts[0]);
            if (header == null || !header.isObject()
                    || !"RS256".equals(header.path("alg").asText())
                    || !"JWT".equalsIgnoreCase(header.path("typ").asText())
                    || header.has("crit") || header.has("jku")
                    || header.has("x5u") || header.has("jwk")) {
                throw new VerificationException("Unsupported or malformed JWT header");
            }

            String kid = header.path("kid").asText();
            if (kid.isBlank() || kid.length() > 128) {
                throw new VerificationException("Missing or malformed JWT key id");
            }

            // Only a public key from the S4 callback-specific pinned JWKS is
            // trusted. No public/private key is accepted from token headers.
            PublicKey publicKey;
            try {
                publicKey = signingKeyProvider.findSigningKey(kid);
            } catch (CachedRemoteJwksKeyStore.JwksConfigurationException ex) {
                throw new ConfigurationException();
            } catch (CachedRemoteJwksKeyStore.JwksUnavailableException ex) {
                throw new KeySourceUnavailableException(ex);
            }
            if (publicKey == null) {
                throw new VerificationException("Unknown S4 callback signing key");
            }

            byte[] signatureBytes = Base64.getUrlDecoder().decode(parts[2]);
            Signature verifier = Signature.getInstance("SHA256withRSA");
            verifier.initVerify(publicKey);
            verifier.update((parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII));
            if (!verifier.verify(signatureBytes)) {
                throw new VerificationException("Invalid JWT signature");
            }

            JsonNode claims = readSegment(parts[1]);
            if (claims == null || !claims.isObject()
                    || !issuer.equals(claims.path("iss").asText())
                    || !hasExpectedAudience(claims.path("aud"))
                    || !subject.equals(claims.path("sub").asText())
                    || !TOKEN_USE.equals(claims.path("token_use").asText())) {
                throw new VerificationException("JWT issuer, audience, subject or token_use is invalid");
            }
            parseCanonicalUuid(claims.path("jti").asText());

            long now = Instant.now(clock).getEpochSecond();
            long issuedAt = numericDate(claims.path("iat"));
            long expiresAt = numericDate(claims.path("exp"));
            if (issuedAt < 0 || expiresAt <= issuedAt
                    || issuedAt > now + clockSkewSeconds
                    || expiresAt <= now - clockSkewSeconds
                    || expiresAt - issuedAt > MAX_TOKEN_LIFETIME_SECONDS) {
                throw new VerificationException("JWT iat/exp validity window is invalid");
            }

            if (claims.has("nbf")) {
                long notBefore = numericDate(claims.path("nbf"));
                if (notBefore < 0 || notBefore > now + clockSkewSeconds
                        || notBefore > expiresAt) {
                    throw new VerificationException("JWT nbf validity is invalid");
                }
            }
        } catch (VerificationException | ConfigurationException | KeySourceUnavailableException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new VerificationException("Invalid S4 callback JWT", ex);
        }
    }

    private boolean hasExpectedAudience(JsonNode aud) {
        if (aud.isTextual()) return audience.equals(aud.asText());
        if (aud.isArray() && aud.size() == 1) {
            JsonNode value = aud.get(0);
            return value.isTextual() && audience.equals(value.asText());
        }
        return false;
    }

    private JsonNode readSegment(String value) throws Exception {
        byte[] decoded = Base64.getUrlDecoder().decode(value);
        return objectMapper.reader()
                .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                .readTree(decoded);
    }

    private static long numericDate(JsonNode node) {
        if (!node.isIntegralNumber() || !node.canConvertToLong()) {
            throw new VerificationException("JWT timestamp claim must be an integer NumericDate");
        }
        return node.asLong();
    }

    private static UUID parseCanonicalUuid(String value) {
        try {
            UUID id = UUID.fromString(value);
            if (!id.toString().equals(value)) throw new VerificationException("JWT jti must be a canonical UUID");
            return id;
        } catch (IllegalArgumentException ex) {
            throw new VerificationException("JWT jti must be a canonical UUID");
        }
    }

    public static class VerificationException extends RuntimeException {
        public VerificationException(String message) { super(message); }
        public VerificationException(String message, Throwable cause) { super(message, cause); }
    }

    public static class ConfigurationException extends RuntimeException {
        public ConfigurationException() {
            super("S4 callback JWKS or identity configuration is not available");
        }
    }

    public static class KeySourceUnavailableException extends RuntimeException {
        public KeySourceUnavailableException(Throwable cause) {
            super("S4 callback signing keys are temporarily unavailable", cause);
        }
    }
}
