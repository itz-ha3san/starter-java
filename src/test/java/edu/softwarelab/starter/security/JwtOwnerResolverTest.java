package edu.softwarelab.starter.security;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.databind.ObjectMapper;
import edu.softwarelab.starter.integration.s1.S1JwksClient;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class JwtOwnerResolverTest {
    private static final String ISSUER = "labbank-s1-acc";
    private static final String AUDIENCE = "labbank-s3-pay";
    private static final String KID = "s1-rsa-2026-01";
    private static final UUID OWNER = UUID.fromString("0192f5a0-5555-7aaa-8bbb-0123456789ab");
    private static final UUID JTI = UUID.fromString("0192f5a0-6666-7aaa-8bbb-0123456789ab");
    private static final Instant NOW = Instant.parse("2026-12-07T12:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    private static KeyPair keyPair;
    private static ObjectMapper mapper;

    @BeforeAll
    static void generateKeyPair() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        keyPair = generator.generateKeyPair();
        mapper = new ObjectMapper();
    }

    private JwtOwnerResolver resolver() {
        return new JwtOwnerResolver(mapper, kid -> KID.equals(kid) ? keyPair.getPublic() : null,
                true, ISSUER, AUDIENCE, 30, CLOCK);
    }

    @Test
    void acceptsValidRs256OwnerJwtAndReturnsCanonicalOwnerUuid() throws Exception {
        String jwt = token("RS256", KID, claims(OWNER.toString(), OWNER.toString(),
                ISSUER, AUDIENCE, "s3_owner",
                NOW.minusSeconds(30).getEpochSecond(),
                NOW.plusSeconds(240).getEpochSecond(),
                NOW.minusSeconds(5).getEpochSecond()));
        assertEquals(OWNER, resolver().resolveOwnerId("Bearer " + jwt).orElseThrow());
    }

    @Test
    void rejectsHs256AndMissingKeyIdBeforeSignatureVerification() throws Exception {
        String hs256 = token("HS256", KID, claims(OWNER.toString(), OWNER.toString(),
                ISSUER, AUDIENCE, "s3_owner",
                NOW.getEpochSecond(), NOW.plusSeconds(120).getEpochSecond(), null));
        String noKid = token("RS256", null, claims(OWNER.toString(), OWNER.toString(),
                ISSUER, AUDIENCE, "s3_owner",
                NOW.getEpochSecond(), NOW.plusSeconds(120).getEpochSecond(), null));

        assertThrows(OwnerResolver.AuthenticationException.class,
                () -> resolver().resolveOwnerId("Bearer " + hs256));
        assertThrows(OwnerResolver.AuthenticationException.class,
                () -> resolver().resolveOwnerId("Bearer " + noKid));
    }

    @Test
    void rejectsTamperedSignatureAndUnknownKid() throws Exception {
        String jwt = token("RS256", KID, claims(OWNER.toString(), OWNER.toString(),
                ISSUER, AUDIENCE, "s3_owner",
                NOW.getEpochSecond(), NOW.plusSeconds(120).getEpochSecond(), null));
        String[] parts = jwt.split("\\.");
        String tampered = parts[0] + "." + parts[1] + "." + Base64.getUrlEncoder()
                .withoutPadding().encodeToString("bad-signature".getBytes(StandardCharsets.US_ASCII));
        String unknownKid = token("RS256", "untrusted-kid", claims(OWNER.toString(), OWNER.toString(),
                ISSUER, AUDIENCE, "s3_owner",
                NOW.getEpochSecond(), NOW.plusSeconds(120).getEpochSecond(), null));

        assertThrows(OwnerResolver.AuthenticationException.class,
                () -> resolver().resolveOwnerId("Bearer " + tampered));
        assertThrows(OwnerResolver.AuthenticationException.class,
                () -> resolver().resolveOwnerId("Bearer " + unknownKid));
    }

    @Test
    void enforcesIssuerAudienceAndTokenUse() throws Exception {
        assertRejected(claims(OWNER.toString(), OWNER.toString(), "wrong-issuer", AUDIENCE,
                "s3_owner", NOW.getEpochSecond(), NOW.plusSeconds(120).getEpochSecond(), null));
        assertRejected(claims(OWNER.toString(), OWNER.toString(), ISSUER, "another-service",
                "s3_owner", NOW.getEpochSecond(), NOW.plusSeconds(120).getEpochSecond(), null));
        assertRejected(claims(OWNER.toString(), OWNER.toString(), ISSUER, AUDIENCE,
                "s4_callback", NOW.getEpochSecond(), NOW.plusSeconds(120).getEpochSecond(), null));
    }

    @Test
    void requiresOwnerAndSubjectToMatchAndAllRequiredClaims() throws Exception {
        assertRejected(claims(OWNER.toString(), UUID.randomUUID().toString(), ISSUER, AUDIENCE,
                "s3_owner", NOW.getEpochSecond(), NOW.plusSeconds(120).getEpochSecond(), null));
        assertRejected(Map.of(
                "iss", ISSUER, "aud", AUDIENCE, "sub", OWNER.toString(),
                "owner_id", OWNER.toString(), "token_use", "s3_owner",
                "iat", NOW.getEpochSecond(), "exp", NOW.plusSeconds(120).getEpochSecond()));
        assertRejected(claims("not-a-uuid", "not-a-uuid", ISSUER, AUDIENCE,
                "s3_owner", NOW.getEpochSecond(), NOW.plusSeconds(120).getEpochSecond(), null));
    }

    @Test
    void enforcesExpiryNotBeforeAndMaximumLifetime() throws Exception {
        assertRejected(claims(OWNER.toString(), OWNER.toString(), ISSUER, AUDIENCE,
                "s3_owner", NOW.minusSeconds(600).getEpochSecond(),
                NOW.minusSeconds(300).getEpochSecond(), null));
        assertRejected(claims(OWNER.toString(), OWNER.toString(), ISSUER, AUDIENCE,
                "s3_owner", NOW.getEpochSecond(),
                NOW.plusSeconds(360).getEpochSecond(), null));
        assertRejected(claims(OWNER.toString(), OWNER.toString(), ISSUER, AUDIENCE,
                "s3_owner", NOW.getEpochSecond(),
                NOW.plusSeconds(120).getEpochSecond(),
                NOW.plusSeconds(60).getEpochSecond()));
        assertRejected(claims(OWNER.toString(), OWNER.toString(), ISSUER, AUDIENCE,
                "s3_owner", NOW.plusSeconds(60).getEpochSecond(),
                NOW.plusSeconds(180).getEpochSecond(), null));
    }

    @Test
    void rejectsMalformedBearerAndOversizedJwt() {
        assertThrows(OwnerResolver.AuthenticationException.class,
                () -> resolver().resolveOwnerId(null));
        assertThrows(OwnerResolver.AuthenticationException.class,
                () -> resolver().resolveOwnerId("Basic abc"));
        assertThrows(OwnerResolver.AuthenticationException.class,
                () -> resolver().resolveOwnerId("Bearer " + "a".repeat(8193)));
        assertThrows(OwnerResolver.AuthenticationException.class,
                () -> resolver().resolveOwnerId("Bearer a.b.c "));
        assertThrows(OwnerResolver.AuthenticationException.class,
                () -> resolver().resolveOwnerId("Bearer \t"));
    }

    @Test
    void disabledModeDoesNotRequireAConfiguredSigningKeyProvider() {
        JwtOwnerResolver disabled = new JwtOwnerResolver(mapper, null, false,
                ISSUER, AUDIENCE, 30, CLOCK);
        assertTrue(disabled.resolveOwnerId(null).isEmpty());
    }

    @Test
    void failsClosedWhenOwnerAuthenticationHasInvalidConfiguration() {
        JwtOwnerResolver tooMuchSkew = new JwtOwnerResolver(mapper, kid -> keyPair.getPublic(),
                true, ISSUER, AUDIENCE, 31, CLOCK);
        assertThrows(OwnerResolver.ConfigurationException.class,
                () -> tooMuchSkew.resolveOwnerId("Bearer anything"));
    }

    @Test
    void propagatesJwksOutageAsInfrastructureFailureNotAuthenticationFailure() {
        JwtOwnerResolver unavailable = new JwtOwnerResolver(mapper, kid -> {
            throw new S1JwksClient.JwksUnavailableException();
        }, true, ISSUER, AUDIENCE, 30, CLOCK);
        String jwt;
        try {
            jwt = token("RS256", KID, claims(OWNER.toString(), OWNER.toString(),
                    ISSUER, AUDIENCE, "s3_owner",
                    NOW.getEpochSecond(), NOW.plusSeconds(120).getEpochSecond(), null));
        } catch (Exception ex) {
            throw new AssertionError(ex);
        }
        assertThrows(S1JwksClient.JwksUnavailableException.class,
                () -> unavailable.resolveOwnerId("Bearer " + jwt));
    }

    private static void assertRejected(Map<String, Object> claims) throws Exception {
        String jwt = token("RS256", KID, claims);
        assertThrows(OwnerResolver.AuthenticationException.class,
                () -> new JwtOwnerResolver(mapper, kid -> keyPair.getPublic(), true,
                        ISSUER, AUDIENCE, 30, CLOCK).resolveOwnerId("Bearer " + jwt));
    }

    private static Map<String, Object> claims(String owner, String subject,
                                               String issuer, String audience, String tokenUse,
                                               long issuedAt, long expiresAt, Long notBefore) {
        var claims = new java.util.LinkedHashMap<String, Object>();
        claims.put("iss", issuer);
        claims.put("aud", audience);
        claims.put("sub", subject);
        claims.put("owner_id", owner);
        claims.put("token_use", tokenUse);
        claims.put("iat", issuedAt);
        claims.put("exp", expiresAt);
        claims.put("jti", JTI.toString());
        if (notBefore != null) claims.put("nbf", notBefore);
        return claims;
    }

    private static String token(String algorithm, String kid, Map<String, Object> claims)
            throws Exception {
        var header = new java.util.LinkedHashMap<String, Object>();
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
