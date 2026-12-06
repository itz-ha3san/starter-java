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
        return new JwtOwnerResolver(mapper, true, SECRET, "owner_id", CLOCK);
    }

    @Test void resolvesValidHs256OwnerToken() throws Exception {
        String jwt = token(SECRET, "HS256", Map.of("owner_id", OWNER.toString(),
                "exp", NOW.plusSeconds(120).getEpochSecond()));
        assertEquals(OWNER, resolver().resolveOwnerId("Bearer " + jwt).orElseThrow());
    }

    @Test void supportsConfiguredClaimName() throws Exception {
        String jwt = token(SECRET, "HS256", Map.of("sub", OWNER.toString(),
                "exp", NOW.plusSeconds(120).getEpochSecond()));
        JwtOwnerResolver subjectResolver = new JwtOwnerResolver(mapper, true, SECRET, "sub", CLOCK);
        assertEquals(OWNER, subjectResolver.resolveOwnerId("Bearer " + jwt).orElseThrow());
    }

    @Test void disabledModePreservesExistingBehavior() {
        JwtOwnerResolver disabled = new JwtOwnerResolver(mapper, false, "", "", CLOCK);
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
                "exp", NOW.minusSeconds(1).getEpochSecond()));
        String missing = token(SECRET, "HS256", Map.of("owner_id", OWNER.toString()));
        assertThrows(OwnerResolver.AuthenticationException.class,
                () -> resolver().resolveOwnerId("Bearer " + expired));
        assertThrows(OwnerResolver.AuthenticationException.class,
                () -> resolver().resolveOwnerId("Bearer " + missing));
    }

    @Test void rejectsFutureNbf() throws Exception {
        String jwt = token(SECRET, "HS256", Map.of("owner_id", OWNER.toString(),
                "exp", NOW.plusSeconds(120).getEpochSecond(), "nbf", NOW.plusSeconds(10).getEpochSecond()));
        assertThrows(OwnerResolver.AuthenticationException.class,
                () -> resolver().resolveOwnerId("Bearer " + jwt));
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

    @Test void failsClosedWhenEnabledWithoutConfiguration() {
        JwtOwnerResolver unconfigured = new JwtOwnerResolver(mapper, true, "short", "", CLOCK);
        assertFalse(unconfigured.isConfigured());
        assertThrows(OwnerResolver.ConfigurationException.class,
                () -> unconfigured.resolveOwnerId("Bearer a.b.c"));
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
