package edu.softwarelab.starter.integration.s4;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.stereotype.Component;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

@Component
/**
 * Minimal strict verifier for the proposed S4 -> S3 callback JWT profile.
 *
 * <p>The provider contract says Bearer JWT but does not yet publish the callback
 * issuer/audience/signing-key exchange. This implementation deliberately uses
 * an explicit HS256 shared-secret profile and fails closed until S4 confirms
 * that profile and both services receive the same secret from their secret
 * stores. It never trusts a JWT merely because it decodes.
 */
@Component
public class S4CallbackJwtVerifier {

    private final ObjectMapper objectMapper;
    private final String secret;
    private final String issuer;
    private final String audience;

    public S4CallbackJwtVerifier(
            ObjectMapper objectMapper,
            @Value("${s4.callback.jwt-secret:}") String secret,
            @Value("${s4.callback.jwt-issuer:labbank-s4-rsk}") String issuer,
            @Value("${s4.callback.jwt-audience:s3-payment-service}") String audience) {
        this.objectMapper = objectMapper;
        this.secret = secret == null ? "" : secret;
        this.issuer = issuer;
        this.audience = audience;
    }

    public boolean isConfigured() {
        return secret.getBytes(StandardCharsets.UTF_8).length >= 32
                && issuer != null && !issuer.isBlank()
                && audience != null && !audience.isBlank();
    }

    public void verify(String compactJwt) {
        if (!isConfigured()) {
            throw new VerificationException("S4 callback JWT verification is not configured");
        }
        if (compactJwt == null || compactJwt.length() > 8192) {
            throw new VerificationException("Missing or oversized Bearer token");
        }

        String[] parts = compactJwt.split("\\.", -1);
        if (parts.length != 3 || parts[0].isBlank() || parts[1].isBlank() || parts[2].isBlank()) {
            throw new VerificationException("Malformed compact JWT");
        }

        try {
            JsonNode header = objectMapper.readTree(decode(parts[0]));
            if (!"HS256".equals(header.path("alg").asText())
                    || (header.has("typ") && !"JWT".equalsIgnoreCase(header.path("typ").asText()))) {
                throw new VerificationException("Unsupported JWT algorithm or type");
            }

            byte[] expected = hmac(parts[0] + "." + parts[1]);
            byte[] supplied = Base64.getUrlDecoder().decode(parts[2]);
            if (!MessageDigest.isEqual(expected, supplied)) {
                throw new VerificationException("Invalid JWT signature");
            }

            JsonNode claims = objectMapper.readTree(decode(parts[1]));
            if (!issuer.equals(claims.path("iss").asText())) {
                throw new VerificationException("Invalid JWT issuer");
            }
            if (!hasAudience(claims.path("aud"))) {
                throw new VerificationException("Invalid JWT audience");
            }

            long now = Instant.now().getEpochSecond();
            if (!claims.path("exp").canConvertToLong()
                    || claims.path("exp").asLong() <= now) {
                throw new VerificationException("Expired or missing JWT exp claim");
            }
            if (claims.has("nbf")) {
                if (!claims.path("nbf").canConvertToLong()) {
                    throw new VerificationException("JWT nbf claim must be an integer timestamp");
                }
                if (claims.path("nbf").asLong() > now) {
                    throw new VerificationException("JWT is not active yet");
                }
            }
        } catch (VerificationException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new VerificationException("Invalid callback JWT", ex);
        }
    }

    private boolean hasAudience(JsonNode aud) {
        if (aud.isTextual()) return audience.equals(aud.asText());
        if (aud.isArray()) {
            for (JsonNode value : aud) {
                if (audience.equals(value.asText())) return true;
            }
        }
        return false;
    }

    private byte[] decode(String value) {
        return Base64.getUrlDecoder().decode(value);
    }

    private byte[] hmac(String signingInput) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return mac.doFinal(signingInput.getBytes(StandardCharsets.US_ASCII));
    }

    public static class VerificationException extends RuntimeException {
        public VerificationException(String message) { super(message); }
        public VerificationException(String message, Throwable cause) { super(message, cause); }
    }
}
