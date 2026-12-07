package edu.softwarelab.starter.integration.s1;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static org.junit.jupiter.api.Assertions.*;

import java.math.BigInteger;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

class S1JwksClientTest {
    private static final String KID = "s1-rsa-test-01";
    private WireMockServer s1;
    private KeyPair keyPair;
    private S1JwksClient client;

    @BeforeEach
    void setUp() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        keyPair = generator.generateKeyPair();

        s1 = new WireMockServer(0);
        s1.start();
        client = new S1JwksClient(RestClient.builder(), new ObjectMapper(),
                s1.baseUrl() + "/.well-known/jwks.json", 300, 500, 1000,
                Clock.fixed(Instant.parse("2026-12-07T12:00:00Z"), ZoneOffset.UTC));
    }

    @AfterEach
    void tearDown() {
        if (s1 != null) s1.stop();
    }

    @Test
    void loadsTrustedRs256RsaKeyAndCachesIt() throws Exception {
        stubSingleJwk(jwk(KID, keyPair));

        var first = client.findSigningKey(KID);
        var second = client.findSigningKey(KID);

        assertNotNull(first);
        assertEquals(keyPair.getPublic(), first);
        assertSame(first, second);
        s1.verify(1, getRequestedFor(urlEqualTo("/.well-known/jwks.json")));
    }

    @Test
    void refreshesExactlyOnceWhenKidIsUnknownInFreshCache() throws Exception {
        stubSingleJwk(jwk(KID, keyPair));

        assertNotNull(client.findSigningKey(KID)); // prime the cache
        assertNull(client.findSigningKey("not-published"));

        // Initial cache population + exactly one forced refresh for the unknown kid.
        s1.verify(2, getRequestedFor(urlEqualTo("/.well-known/jwks.json")));
    }

    @Test
    void discoversNewRotationKeyWithOneForcedRefreshAndKeepsOldKeyUsable() throws Exception {
        stubSingleJwk(jwk(KID, keyPair));
        assertEquals(keyPair.getPublic(), client.findSigningKey(KID));

        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair rotated = generator.generateKeyPair();
        s1.resetAll();
        stubJwksBody("{\"keys\":[" + jwk(KID, keyPair) + ","
                + jwk("s1-rsa-2026-02", rotated) + "]}");

        assertEquals(rotated.getPublic(), client.findSigningKey("s1-rsa-2026-02"));
        assertEquals(keyPair.getPublic(), client.findSigningKey(KID));
        s1.verify(1, getRequestedFor(urlEqualTo("/.well-known/jwks.json")));
    }

    @Test
    void ignoresKeysNotExplicitlyMarkedForRs256SignatureUse() throws Exception {
        String valid = jwk(KID, keyPair);
        String body = """
                {"keys":[
                  %s,
                  {"kty":"RSA","use":"enc","alg":"RS256","kid":"enc-key","n":"AQ","e":"AQ"},
                  {"kty":"RSA","use":"sig","alg":"PS256","kid":"ps-key","n":"AQ","e":"AQ"}
                ]}
                """.formatted(valid);
        stubJwksBody(body);

        assertNull(client.findSigningKey("enc-key"));
    }

    @Test
    void failsClosedForMalformedOrWeakRsaKey() {
        stubJwksBody("""
                {"keys":[
                  {"kty":"RSA","use":"sig","alg":"RS256","kid":"weak","n":"AQ","e":"Aw"}
                ]}
                """);

        assertThrows(S1JwksClient.JwksUnavailableException.class,
                () -> client.findSigningKey("weak"));
    }

    @Test
    void ignoresKeysWhoseKeyOperationsDoNotPermitVerification() throws Exception {
        String valid = jwk(KID, keyPair);
        String signingOnly = jwk(KID + "-sign-only", keyPair)
                .replace("\\"kid\\":\\""+KID+"-sign-only\\"", "\\"kid\\":\\""+KID+"-sign-only\\",\\"key_ops\\":[\\"sign\\"]");
        stubJwksBody("{\\"keys\\":[" + valid + "," + signingOnly + "]}");

        assertEquals(keyPair.getPublic(), client.findSigningKey(KID));
        assertNull(client.findSigningKey(KID + "-sign-only"));
    }

    @Test
    void refusesToFollowRedirectsFromPinnedJwksEndpoint() {
        s1.stubFor(get(urlEqualTo("/.well-known/jwks.json"))
                .willReturn(aResponse().withStatus(302)
                        .withHeader("Location", "https://attacker.example/keys.json")));

        assertThrows(S1JwksClient.JwksUnavailableException.class,
                () -> client.findSigningKey(KID));
        s1.verify(1, getRequestedFor(urlEqualTo("/.well-known/jwks.json")));
    }

    @Test
    void rejectsDuplicateKeyIdsInProviderDocument() throws Exception {
        String one = jwk(KID, keyPair);
        String body = "{\"keys\":[" + one + "," + one + "]}";
        stubJwksBody(body);

        assertThrows(S1JwksClient.JwksUnavailableException.class,
                () -> client.findSigningKey(KID));
    }

    @Test
    void missingJwksUriIsAConfigurationFailure() {
        S1JwksClient unconfigured = new S1JwksClient(RestClient.builder(),
                new ObjectMapper(), "", 300, 500, 1000,
                Clock.systemUTC());
        assertThrows(S1JwksClient.JwksConfigurationException.class,
                () -> unconfigured.findSigningKey(KID));
    }

    @Test
    void providerHttpFailureIsUnavailableAndNotAnEmptyKeySet() {
        s1.stubFor(get(urlEqualTo("/.well-known/jwks.json"))
                .willReturn(aResponse().withStatus(503)));
        assertThrows(S1JwksClient.JwksUnavailableException.class,
                () -> client.findSigningKey(KID));
    }

    private void stubSingleJwk(String key) {
        stubJwksBody("{\"keys\":[" + key + "]}");
    }

    private void stubJwksBody(String body) {
        s1.stubFor(get(urlEqualTo("/.well-known/jwks.json"))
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
