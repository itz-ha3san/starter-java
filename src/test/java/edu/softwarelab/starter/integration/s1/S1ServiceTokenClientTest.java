package edu.softwarelab.starter.integration.s1;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static org.junit.jupiter.api.Assertions.*;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import com.github.tomakehurst.wiremock.WireMockServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

class S1ServiceTokenClientTest {
    private static final String CLIENT_ID = "s3-payment-service";
    private static final String CLIENT_SECRET = "s3-service-secret-0123456789abcdef";
    private WireMockServer s1;
    private S1ServiceTokenClient client;

    @BeforeEach
    void setUp() {
        s1 = new WireMockServer(0);
        s1.start();
        client = new S1ServiceTokenClient(
                RestClient.builder(), s1.baseUrl(), CLIENT_ID, CLIENT_SECRET,
                true, 500, 1000, Clock.fixed(
                Instant.parse("2026-12-07T12:00:00Z"), ZoneOffset.UTC));
    }

    @AfterEach
    void tearDown() {
        if (s1 != null) s1.stop();
    }

    @Test
    void obtainsAndCachesDedicatedScopedBearerToken() {
        stubToken("s1-service-token-1", 300, "accounts.transfer:recheck");

        assertEquals("s1-service-token-1", client.accessToken());
        assertEquals("s1-service-token-1", client.accessToken());

        s1.verify(1, postRequestedFor(urlEqualTo("/api/v1/auth/service-token"))
                .withBasicAuth(new com.github.tomakehurst.wiremock.client.BasicCredentials(CLIENT_ID, CLIENT_SECRET))
                .withRequestBody(containing("grant_type=client_credentials"))
                .withRequestBody(containing("scope=accounts.transfer%3Arecheck")));
    }

    @Test
    void failsClosedWhenScopeIsNotGranted() {
        stubToken("s1-token-no-scope", 300, "accounts.read");

        assertThrows(S1ServiceTokenClient.ServiceUnavailableException.class,
                () -> client.accessToken());
    }

    @Test
    void rejectsTokensThatIncludeAdditionalScopesBeyondTheDedicatedPermission() {
        stubToken("s1-token-too-broad", 300,
                "accounts.transfer:recheck accounts.read");

        assertThrows(S1ServiceTokenClient.ServiceUnavailableException.class,
                () -> client.accessToken());
    }

    @Test
    void failsClosedWhenTokenLifetimeExceedsContractMaximum() {
        stubToken("s1-token-too-long", 600, "accounts.transfer:recheck");

        assertThrows(S1ServiceTokenClient.ServiceUnavailableException.class,
                () -> client.accessToken());
    }

    @Test
    void failsClosedWhenTokenEndpointRejectsConfiguredClient() {
        s1.stubFor(post(urlEqualTo("/api/v1/auth/service-token"))
                .willReturn(aResponse().withStatus(401)));

        assertThrows(S1ServiceTokenClient.ServiceUnavailableException.class,
                () -> client.accessToken());
    }

    @Test
    void doesNotFollowRedirectFromS1ServiceTokenEndpoint() {
        s1.stubFor(post(urlEqualTo("/api/v1/auth/service-token"))
                .willReturn(aResponse().withStatus(302)
                        .withHeader("Location", "/credential-capture")));

        assertThrows(S1ServiceTokenClient.ServiceUnavailableException.class,
                () -> client.accessToken());
        s1.verify(0, postRequestedFor(urlEqualTo("/credential-capture")));
        s1.verify(0, getRequestedFor(urlEqualTo("/credential-capture")));
        s1.verify(1, postRequestedFor(urlEqualTo("/api/v1/auth/service-token")));
    }

    @Test
    void rejectsNonLocalHttpEndpointBeforeSendingAnyCredential() {
        assertThrows(IllegalArgumentException.class, () -> new S1ServiceTokenClient(
                RestClient.builder(), "http://s1.internal:8081",
                CLIENT_ID, CLIENT_SECRET, true, 500, 1000, Clock.systemUTC()));
    }
    @Test
    void acceptsOnlyTheExactInternalComposeAccountEndpointOverHttp() {
        S1ServiceTokenClient internal = new S1ServiceTokenClient(
                RestClient.builder(), "http://account:8081", CLIENT_ID, CLIENT_SECRET,
                true, 500, 1000, Clock.systemUTC());

        assertTrue(internal.isEnabled());
        assertThrows(IllegalArgumentException.class, () -> new S1ServiceTokenClient(
                RestClient.builder(), "http://account:8082", CLIENT_ID, CLIENT_SECRET,
                true, 500, 1000, Clock.systemUTC()));
    }

    @Test
    void rejectsAClientIdentityOtherThanTheProvisionedS3Service() {
        S1ServiceTokenClient wrongClient = new S1ServiceTokenClient(
                RestClient.builder(), s1.baseUrl(), "another-service",
                CLIENT_SECRET, true, 500, 1000, Clock.systemUTC());

        assertThrows(S1ServiceTokenClient.ConfigurationException.class,
                () -> wrongClient.accessToken());
        s1.verify(0, postRequestedFor(urlEqualTo("/api/v1/auth/service-token")));
    }

    @Test
    void refusesToCallTokenEndpointWhenClientCredentialsAreMissing() {
        S1ServiceTokenClient unconfigured = new S1ServiceTokenClient(
                RestClient.builder(), s1.baseUrl(), "", "", true, 500, 1000,
                Clock.systemUTC());

        assertThrows(S1ServiceTokenClient.ConfigurationException.class,
                () -> unconfigured.accessToken());
        s1.verify(0, postRequestedFor(urlEqualTo("/api/v1/auth/service-token")));
    }

    @Test
    void disabledServiceRevalidationHasNoCredentialOrNetworkFallback() {
        S1ServiceTokenClient disabled = new S1ServiceTokenClient(
                RestClient.builder(), "http://account:8081", CLIENT_ID, CLIENT_SECRET,
                false, 500, 1000, Clock.systemUTC());

        assertFalse(disabled.isEnabled());
        assertThrows(S1ServiceTokenClient.ConfigurationException.class,
                () -> disabled.accessToken());
        s1.verify(0, postRequestedFor(urlEqualTo("/api/v1/auth/service-token")));
    }

    private void stubToken(String token, long expiresIn, String scope) {
        s1.stubFor(post(urlEqualTo("/api/v1/auth/service-token"))
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "access_token":"%s",
                                  "token_type":"Bearer",
                                  "expires_in":%d,
                                  "scope":"%s"
                                }
                                """.formatted(token, expiresIn, scope))));
    }
}
