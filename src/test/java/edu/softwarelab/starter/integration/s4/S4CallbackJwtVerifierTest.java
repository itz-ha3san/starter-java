package edu.softwarelab.starter.integration.s4;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

class S4CallbackJwtVerifierTest {

    private static final String SECRET = "0123456789abcdef0123456789abcdef";
    private final ObjectMapper mapper = new ObjectMapper();
    private final S4CallbackJwtVerifier verifier =
            new S4CallbackJwtVerifier(mapper, SECRET, "labbank-s4-rsk", "s3-payment-service");

    @Test
    void acceptsValidHs256CallbackTokenWithExpectedIssuerAudienceAndExpiry() throws Exception {
        String token = token(SECRET, "labbank-s4-rsk", "s3-payment-service",
                Instant.now().plusSeconds(120).getEpochSecond(), null);

        assertDoesNotThrow(() -> verifier.verify(token));
    }

    @Test
    void rejectsTamperedSignature() throws Exception {
        String token = token("different-secret-0123456789abcdef",
                "labbank-s4-rsk", "s3-payment-service",
                Instant.now().plusSeconds(120).getEpochSecond(), null);

        assertThrows(S4CallbackJwtVerifier.VerificationException.class,
                () -> verifier.verify(token));
    }

    @Test
    void rejectsExpiredToken() throws Exception {
        String token = token(SECRET, "labbank-s4-rsk", "s3-payment-service",
                Instant.now().minusSeconds(1).getEpochSecond(), null);

        assertThrows(S4CallbackJwtVerifier.VerificationException.class,
                () -> verifier.verify(token));
    }

    @Test
    void rejectsWrongAudienceAndUnapprovedAlgorithm() throws Exception {
        String wrongAudience = token(SECRET, "labbank-s4-rsk", "labbank-s4-rsk-api",
                Instant.now().plusSeconds(120).getEpochSecond(), null);
        assertThrows(S4CallbackJwtVerifier.VerificationException.class,
                () -> verifier.verify(wrongAudience));

        String none = unsignedToken("none", Map.of(
                "iss", "labbank-s4-rsk",
                "aud", "s3-payment-service",
                "exp", Instant.now().plusSeconds(120).getEpochSecond()));
        assertThrows(S4CallbackJwtVerifier.VerificationException.class,
                () -> verifier.verify(none));
    }

    @Test
    void rejectsMissingOrTooShortSharedSecretConfiguration() {
        S4CallbackJwtVerifier unconfigured =
                new S4CallbackJwtVerifier(mapper, "short", "labbank-s4-rsk", "s3-payment-service");

        assertFalse(unconfigured.isConfigured());
        assertThrows(S4CallbackJwtVerifier.VerificationException.class,
                () -> unconfigured.verify("a.b.c"));
    }

    private String token(String secret, String issuer, String audience, long exp, Long nbf)
            throws Exception {
        Map<String, Object> claims = new java.util.LinkedHashMap<>();
        claims.put("iss", issuer);
        claims.put("aud", audience);
        claims.put("exp", exp);
        if (nbf != null) claims.put("nbf", nbf);
        String header = encode(mapper.writeValueAsBytes(Map.of("alg", "HS256", "typ", "JWT")));
        String payload = encode(mapper.writeValueAsBytes(claims));
        String signingInput = header + "." + payload;
        return signingInput + "." + encode(hmac(secret, signingInput));
    }

    private String unsignedToken(String algorithm, Map<String, Object> claims) throws Exception {
        return encode(mapper.writeValueAsBytes(Map.of("alg", algorithm, "typ", "JWT")))
                + "." + encode(mapper.writeValueAsBytes(claims)) + ".AA";
    }

    private static byte[] hmac(String secret, String signingInput) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return mac.doFinal(signingInput.getBytes(StandardCharsets.US_ASCII));
    }

    private static String encode(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
