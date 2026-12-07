package edu.softwarelab.starter.security;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

class JwtOwnerResolverTest {
    private static final String SECRET = "0123456789abcdef0123456789abcdef";
    private static final UUID OWNER = UUID.fromString("0192f5a0-5555-7aaa-8bbb-0123456789ab");
    private static final Instant NOW = Instant.parse("2026-12-06T12:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private final ObjectMapper mapper = new ObjectMapper();

    private JwtOwnerResolver resolver() {
        return new JwtOwnerResolver(mapper, true, SECRET, CLOCK);
    }

    @Test void resolvesValidHs256OwnerTokenAndAcceptsElapsedNbf() throws Exception {
        String jwt = token(SECRET, "HS256", Map.of("owner_id", OWNER.toString(),
                "iat", NOW.minusSeconds(10).getEpochSecond(),
                "nbf", NOW.minusSeconds(5).getEpochSecond(),
                "exp", NOW.plusSeconds(120).getEpochSecond()));
        assertEquals(OWNER, resolver().resolveOwnerId("Bearer " + jwt).orElseThrow());
    }

    @Test void rejectsMissingContractOwnerClaimEvenWhenSubjectExists() throws Exception {
        String jwt = token(SECRET, "HS256", Map.of("sub", OWNER.toString(),
                "exp", NOW.plusSeconds(120).getEpochSecond()));
        assertThrows(OwnerResolver.AuthenticationException.class,
                () -> resolver().resolveOwnerId("Bearer " + jwt));
    }

    @Test void disabledModePreservesExistingBehavior() {
        JwtOwnerResolver disabled = new JwtOwnerResolver(mapper, false, "", CLOCK);
        assertFalse(disabled.isEnabled());
        assertTrue(disabled.resolveOwnerId(null).isEmpty());
    }

    @Test void rejectsMissingOrMalformedBearerHeader() {
        assertThrows(OwnerResolver.AuthenticationException.class, () -> resolver().resolveOwnerId(null));
        assertThrows(OwnerResolver.AuthenticationException.class, () -> resolver().resolveOwnerId("Basic abc"));
        assertThrows(OwnerResolver.AuthenticationException.class, () -> resolver().resolveOwnerId("Bearer "));
    }

    @Test void rejectsTamperedSignature() throws Exception {
        String jwt = token("different-secret-0123456789abcdef", "HS256", Map.of(
                "owner_id", OWNER.toString(), "exp", NOW.plusSeconds(120).getEpochSecond()));
        assertThrows(OwnerResolver.AuthenticationException.class,
                () -> resolver().resolveOwnerId("Bearer " + jwt));
    }

    @Test void rejectsExpiredOrMissingExp() throws Exception {
        String expired = token(SECRET, "HS256", Map.of("owner_id", OWNER.toString(),
                "exp", NOW.getEpochSecond()));
        String missing = token(SECRET, "HS256", Map.of("owner_id", OWNER.toString()));
        assertThrows(OwnerResolver.AuthenticationException.class,
                () -> resolver().resolveOwnerId("Bearer " + expired));
        assertThrows(OwnerResolver.AuthenticationException.class,
                () -> resolver().resolveOwnerId("Bearer " + missing));
    }

    @Test void rejectsFutureOrMalformedNbf() throws Exception {
        String future = token(SECRET, "HS256", Map.of("owner_id", OWNER.toString(),
                "exp", NOW.plusSeconds(120).getEpochSecond(), "nbf", NOW.plusSeconds(10).getEpochSecond()));
        String malformed = token(SECRET, "HS256", Map.of("owner_id", OWNER.toString(),
                "exp", NOW.plusSeconds(120).getEpochSecond(), "nbf", "not-a-timestamp"));
        assertThrows(OwnerResolver.AuthenticationException.class,
                () -> resolver().resolveOwnerId("Bearer " + future));
        assertThrows(OwnerResolver.AuthenticationException.class,
                () -> resolver().resolveOwnerId("Bearer " + malformed));
    }

    @Test void rejectsUnsupportedAlgorithmAndInvalidOwnerUuid() throws Exception {
        String wrongAlg = token(SECRET, "none", Map.of("owner_id", OWNER.toString(),
                "exp", NOW.plusSeconds(120).getEpochSecond()));
        String wrongOwner = token(SECRET, "HS256", Map.of("owner_id", "not-a-uuid",
                "exp", NOW.plusSeconds(120).getEpochSecond()));
        assertThrows(OwnerResolver.AuthenticationException.class,
                () -> resolver().resolveOwnerId("Bearer " + wrongAlg));
        assertThrows(OwnerResolver.AuthenticationException.class,
                () -> resolver().resolveOwnerId("Bearer " + wrongOwner));
    }

    @Test void rejectsNonCanonicalUuid() throws Exception {
        String jwt = token(SECRET, "HS256", Map.of("owner_id", "0192f5a055557aaa8bbb0123456789ab",
                "exp", NOW.plusSeconds(120).getEpochSecond()));
        assertThrows(OwnerResolver.AuthenticationException.class,
                () -> resolver().resolveOwnerId("Bearer " + jwt));
    }

    @Test void requiresAtLeast32SecretBytesWhenEnabled() {
        JwtOwnerResolver tooShort = new JwtOwnerResolver(mapper, true, "1234567890123456789012345678901", CLOCK);
        assertFalse(tooShort.isConfigured());
        assertThrows(OwnerResolver.ConfigurationException.class,
                () -> tooShort.resolveOwnerId("Bearer a.b.c"));

        JwtOwnerResolver validLength = new JwtOwnerResolver(mapper, true, SECRET, CLOCK);
        assertTrue(validLength.isConfigured());
    }

    private String token(String secret, String algorithm, Map<String, Object> claims) throws Exception {
        String header = encode(mapper.writeValueAsBytes(Map.of("alg", algorithm, "typ", "JWT")));
        String payload = encode(mapper.writeValueAsBytes(new LinkedHashMap<>(claims)));
        String input = header + "." + payload;
        return input + "." + encode(hmac(secret, input));
    }

    private static byte[] hmac(String secret, String input) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return mac.doFinal(input.getBytes(StandardCharsets.US_ASCII));
    }

    private static String encode(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
