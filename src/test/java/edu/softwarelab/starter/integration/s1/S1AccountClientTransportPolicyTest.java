package edu.softwarelab.starter.integration.s1;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

class S1AccountClientTransportPolicyTest {

    @Test
    void acceptsPlatformAccountDockerDnsOverHttpWithoutGlobalOverride() {
        assertDoesNotThrow(() -> new S1AccountClient(
                RestClient.builder(), "http://account:8081", 500, 2_000, false));
    }

    @Test
    void rejectsAccountDockerDnsOnUnexpectedPort() {
        assertThrows(IllegalArgumentException.class,
                () -> new S1AccountClient(
                        RestClient.builder(), "http://account:8082", 500, 2_000, false));
    }

    @Test
    void rejectsArbitraryNonLoopbackHttpWhenInsecureTransportIsDisabled() {
        assertThrows(IllegalArgumentException.class,
                () -> new S1AccountClient(
                        RestClient.builder(), "http://account.example.test:8081", 500, 2_000, false));
    }

    @Test
    void acceptsExternalHttpOnlyWithExplicitDevelopmentOverride() {
        assertDoesNotThrow(() -> new S1AccountClient(
                RestClient.builder(), "http://account.example.test:8081", 500, 2_000, true));
    }

    @Test
    void acceptsHttpsWhenOverrideIsDisabled() {
        assertDoesNotThrow(() -> new S1AccountClient(
                RestClient.builder(), "https://account.example.test", 500, 2_000, false));
    }

    @Test
    void missingS1EndpointFailsOnlyS1DependentRequests() {
        S1AccountClient disabled =
                new S1AccountClient(RestClient.builder(), "", 500, 2_000, false);
        assertThrows(S1AccountClient.S1UnavailableException.class,
                () -> disabled.getCurrentUserId("test-token", "correlation-id"));
    }
}
