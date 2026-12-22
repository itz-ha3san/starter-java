package edu.softwarelab.starter.integration.s4;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static org.junit.jupiter.api.Assertions.*;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

class S4CallbackJwksClientTest {
    private static final String KID = "s4-callback-2026-01";
    private WireMockServer s4;
    private KeyPair keyPair;
    private S4CallbackJwksClient client;

    @BeforeEach
    void setUp() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        keyPair = generator.generateKeyPair();
        s4 = new WireMockServer(0);
        s4.start();
        client = new S4CallbackJwksClient(RestClient.builder(), new ObjectMapper(),
                s4.baseUrl() + "/.well-known/jwks-s3-callback.json",
                300, 500, 1000, Clock.fixed(
                Instant.parse("2026-12-07T12:00:00Z"), ZoneOffset.UTC));
    }

    @AfterEach
    void tearDown() {
        if (s4 != null) s4.stop();
    }

    @Test
    void rejectsLoopbackHttpsOriginsEvenWithAValidScheme() {
        S4CallbackJwksClient loopback = new S4CallbackJwksClient(
                RestClient.builder(), new ObjectMapper(),
                "https://127.0.0.1:8443/.well-known/jwks-s3-callback.json",
                300, 500, 1000, Clock.systemUTC());
        assertFalse(loopback.isConfigured());
        assertThrows(edu.softwarelab.starter.security.CachedRemoteJwksKeyStore.JwksConfigurationException.class,
                () -> loopback.findSigningKey(KID));
    }

    @Test
    void readsOnlyTheDedicatedS4CallbackJwksAndCachesTheKey() {
        stubJwks(jwk(KID, keyPair));

        assertTrue(client.isConfigured());
        var first = client.findSigningKey(KID);
        var second = client.findSigningKey(KID);

        assertEquals(keyPair.getPublic(), first);
        assertSame(first, second);
        s4.verify(1, getRequestedFor(urlEqualTo("/.well-known/jwks-s3-callback.json")));
    }

    @Test
    void refreshesDedicatedJwksOnceForUnknownKidInFreshCache() {
        stubJwks(jwk(KID, keyPair));
        assertNotNull(client.findSigningKey(KID));

        assertNull(client.findSigningKey("unknown-kid"));
        s4.verify(2, getRequestedFor(urlEqualTo("/.well-known/jwks-s3-callback.json")));
    }

    @Test
    void failsClosedWhenS4CallbackJwksEndpointIsUnavailable() {
        s4.stubFor(get(urlEqualTo("/.well-known/jwks-s3-callback.json"))
                .willReturn(aResponse().withStatus(503)));

        assertThrows(edu.softwarelab.starter.security.CachedRemoteJwksKeyStore.JwksUnavailableException.class,
                () -> client.findSigningKey(KID));
    }

    @Test
    void callbackKeyStoreIsNotConfiguredWithoutItsOwnPinnedUri() {
        S4CallbackJwksClient unconfigured = new S4CallbackJwksClient(
                RestClient.builder(), new ObjectMapper(), "", 300, 500, 1000,
                Clock.systemUTC());

        assertFalse(unconfigured.isConfigured());
        assertThrows(edu.softwarelab.starter.security.CachedRemoteJwksKeyStore.JwksConfigurationException.class,
                () -> unconfigured.findSigningKey(KID));
    }

    private void stubJwks(String key) {
        String body = "{\"keys\":[" + key + "]}";
        s4.stubFor(get(urlEqualTo("/.well-known/jwks-s3-callback.json"))
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody(body)));
    }

    private static String jwk(String kid, KeyPair pair) {
        var rsa = (java.security.interfaces.RSAPublicKey) pair.getPublic();
        String n = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(unsigned(rsa.getModulus().toByteArray()));
        String e = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(unsigned(rsa.getPublicExponent().toByteArray()));
        return """
                {"kty":"RSA","use":"sig","alg":"RS256","kid":"%s","n":"%s","e":"%s"}
                """.formatted(kid, n, e).trim();
    }

    private static byte[] unsigned(byte[] value) {
        if (value.length > 1 && value[0] == 0) {
            return java.util.Arrays.copyOfRange(value, 1, value.length);
        }
        return value;
    }
}
