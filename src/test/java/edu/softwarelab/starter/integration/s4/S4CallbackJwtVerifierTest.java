package edu.softwarelab.starter.integration.s4;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.databind.ObjectMapper;
import edu.softwarelab.starter.security.CachedRemoteJwksKeyStore;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class S4CallbackJwtVerifierTest {
    private static final String ISSUER = "labbank-s4-rsk";
    private static final String AUDIENCE = "labbank-s3-pay-callback";
    private static final String SUBJECT = "s4-review-service";
    private static final String KID = "s4-callback-2026-01";
    private static final UUID JTI = UUID.fromString("0192f5a0-6666-7aaa-8bbb-0123456789ab");
    private static final Instant NOW = Instant.parse("2026-12-07T12:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    private static KeyPair keyPair;
    private static ObjectMapper mapper;

    @BeforeAll
    static void initialize() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        keyPair = generator.generateKeyPair();
        mapper = new ObjectMapper();
    }

    private static S4CallbackJwtVerifier verifier() {
        return new S4CallbackJwtVerifier(mapper,
                kid -> KID.equals(kid) ? keyPair.getPublic() : null,
                true, ISSUER, AUDIENCE, SUBJECT, 30, CLOCK);
    }

    @Test
    void acceptsValidRs256CallbackJwtWithDedicatedIdentity() throws Exception {
        String jwt = token("RS256", KID, claims(ISSUER, AUDIENCE, SUBJECT,
                "s4_review_callback", NOW.minusSeconds(30).getEpochSecond(),
                NOW.plusSeconds(240).getEpochSecond(), NOW.minusSeconds(10).getEpochSecond()));
        assertDoesNotThrow(() -> verifier().verify(jwt));
    }

    @Test
    void rejectsHs256AndMissingKid() throws Exception {
        String hs256 = token("HS256", KID, validClaims());
        String missingKid = token("RS256", null, validClaims());

        assertThrows(S4CallbackJwtVerifier.VerificationException.class,
                () -> verifier().verify(hs256));
        assertThrows(S4CallbackJwtVerifier.VerificationException.class,
                () -> verifier().verify(missingKid));
    }

    @Test
    void rejectsTamperedSignatureAndUnknownKid() throws Exception {
        String jwt = token("RS256", KID, validClaims());
        String[] parts = jwt.split("\\.");
        String tampered = parts[0] + "." + parts[1] + "."
                + Base64.getUrlEncoder().withoutPadding()
                .encodeToString("tampered".getBytes(StandardCharsets.US_ASCII));
        String unknownKid = token("RS256", "not-published", validClaims());

        assertThrows(S4CallbackJwtVerifier.VerificationException.class,
                () -> verifier().verify(tampered));
        assertThrows(S4CallbackJwtVerifier.VerificationException.class,
                () -> verifier().verify(unknownKid));
    }

    @Test
    void rejectsS1OwnerOrS3OutboundIdentityEvenWithValidSignature() throws Exception {
        assertRejected(claims(ISSUER, "labbank-s3-pay", SUBJECT,
                "s4_review_callback", NOW.getEpochSecond(), NOW.plusSeconds(120).getEpochSecond(), null));
        assertRejected(claims(ISSUER, AUDIENCE, "s3-payment-service",
                "s3_owner", NOW.getEpochSecond(), NOW.plusSeconds(120).getEpochSecond(), null));
        assertRejected(claims("labbank-s1-acc", AUDIENCE, SUBJECT,
                "s4_review_callback", NOW.getEpochSecond(), NOW.plusSeconds(120).getEpochSecond(), null));
        assertRejected(claims(ISSUER, AUDIENCE, SUBJECT,
                "s3_owner", NOW.getEpochSecond(), NOW.plusSeconds(120).getEpochSecond(), null));
    }

    @Test
    void rejectsAudienceArrayContainingMoreThanTheDedicatedCallbackAudience() throws Exception {
        Map<String, Object> claims = validClaims();
        claims.put("aud", List.of(AUDIENCE, "labbank-s4-rsk-api"));
        assertRejected(claims);
    }

    @Test
    void rejectsWrongSubjectIssuerAndAudience() throws Exception {
        assertRejected(claims(ISSUER, AUDIENCE, "another-service",
                "s4_review_callback", NOW.getEpochSecond(), NOW.plusSeconds(120).getEpochSecond(), null));
        assertRejected(claims("wrong-issuer", AUDIENCE, SUBJECT,
                "s4_review_callback", NOW.getEpochSecond(), NOW.plusSeconds(120).getEpochSecond(), null));
        assertRejected(claims(ISSUER, "another-audience", SUBJECT,
                "s4_review_callback", NOW.getEpochSecond(), NOW.plusSeconds(120).getEpochSecond(), null));
    }

    @Test
    void rejectsExpiredFutureIssuedAndOverlongTokens() throws Exception {
        assertRejected(claims(ISSUER, AUDIENCE, SUBJECT, "s4_review_callback",
                NOW.minusSeconds(300).getEpochSecond(),
                NOW.minusSeconds(60).getEpochSecond(), null));
        assertRejected(claims(ISSUER, AUDIENCE, SUBJECT, "s4_review_callback",
                NOW.plusSeconds(60).getEpochSecond(),
                NOW.plusSeconds(180).getEpochSecond(), null));
        assertRejected(claims(ISSUER, AUDIENCE, SUBJECT, "s4_review_callback",
                NOW.getEpochSecond(),
                NOW.plusSeconds(360).getEpochSecond(), null));
    }

    @Test
    void rejectsFutureNotBeforeAndMalformedJti() throws Exception {
        assertRejected(claims(ISSUER, AUDIENCE, SUBJECT, "s4_review_callback",
                NOW.getEpochSecond(), NOW.plusSeconds(120).getEpochSecond(),
                NOW.plusSeconds(60).getEpochSecond()));
        Map<String, Object> malformedJti = validClaims();
        malformedJti.put("jti", "not-a-uuid");
        assertRejected(malformedJti);
    }

    @Test
    void rejectsMalformedBearerAndOversizedJwt() {
        assertThrows(S4CallbackJwtVerifier.VerificationException.class,
                () -> verifier().verify(null));
        assertThrows(S4CallbackJwtVerifier.VerificationException.class,
                () -> verifier().verify("a.b.c"));
        assertThrows(S4CallbackJwtVerifier.VerificationException.class,
                () -> verifier().verify("x".repeat(8193)));
    }

    @Test
    void failsClosedWhenDedicatedCallbackJwksIsNotConfigured() {
        S4CallbackJwtVerifier unconfigured = new S4CallbackJwtVerifier(
                mapper, kid -> null, false, ISSUER, AUDIENCE, SUBJECT, 30, CLOCK);
        assertFalse(unconfigured.isConfigured());
        assertThrows(S4CallbackJwtVerifier.ConfigurationException.class,
                () -> unconfigured.verify("a.b.c"));
    }

    @Test
    void treatsJwksOutageAsInfrastructureFailureNotInvalidToken() throws Exception {
        S4CallbackJwtVerifier unavailable = new S4CallbackJwtVerifier(mapper, kid -> {
            throw new CachedRemoteJwksKeyStore.JwksUnavailableException();
        }, true, ISSUER, AUDIENCE, SUBJECT, 30, CLOCK);

        assertThrows(S4CallbackJwtVerifier.KeySourceUnavailableException.class,
                () -> unavailable.verify(token("RS256", KID, validClaims())));
    }

    private static Map<String, Object> validClaims() {
        return claims(ISSUER, AUDIENCE, SUBJECT, "s4_review_callback",
                NOW.getEpochSecond(), NOW.plusSeconds(240).getEpochSecond(), null);
    }

    private static Map<String, Object> claims(String issuer, String audience, String subject,
                                               String tokenUse, long issuedAt, long expiresAt,
                                               Long notBefore) {
        Map<String, Object> claims = new LinkedHashMap<>();
        claims.put("iss", issuer);
        claims.put("aud", audience);
        claims.put("sub", subject);
        claims.put("token_use", tokenUse);
        claims.put("iat", issuedAt);
        claims.put("exp", expiresAt);
        claims.put("jti", JTI.toString());
        if (notBefore != null) claims.put("nbf", notBefore);
        return claims;
    }

    private static void assertRejected(Map<String, Object> claims) throws Exception {
        assertThrows(S4CallbackJwtVerifier.VerificationException.class,
                () -> verifier().verify(token("RS256", KID, claims)));
    }

    private static String token(String algorithm, String kid, Map<String, Object> claims)
            throws Exception {
        Map<String, Object> header = new LinkedHashMap<>();
        header.put("typ", "JWT");
        header.put("alg", algorithm);
        if (kid != null) header.put("kid", kid);
        String encodedHeader = encode(mapper.writeValueAsBytes(header));
        String encodedClaims = encode(mapper.writeValueAsBytes(claims));
        String signingInput = encodedHeader + "." + encodedClaims;
        Signature signer = Signature.getInstance("SHA256withRSA");
        signer.initSign(keyPair.getPrivate());
        signer.update(signingInput.getBytes(StandardCharsets.US_ASCII));
        return signingInput + "." + encode(signer.sign());
    }

    private static String encode(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
