package edu.softwarelab.starter.integration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

/**
 * Proves the S3 web application can start in production mode with its own
 * PostgreSQL available while Kafka and every downstream provider is unreachable.
 * Provider URLs and credentials are syntactically valid production configuration;
 * this test proves availability is not required for process startup/readiness.
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("production")
class DownstreamIndependenceStartupTest {

    private static final String POSTGRES_IMAGE =
            "ghcr.io/infrastructure-as-code/postgres:16-alpine";

    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse(POSTGRES_IMAGE).asCompatibleSubstituteFor("postgres"))
            .withDatabaseName("s3_independence_test")
            .withUsername("s3_independence_test")
            .withPassword("s3_independence_test")
            .withEnv("SSL_ONLY", "false")
            .withUrlParam("sslmode", "disable");

    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .build();

    @LocalServerPort
    private int port;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("DB_HOST", POSTGRES::getHost);
        registry.add("DB_PORT", () -> POSTGRES.getMappedPort(5432));
        registry.add("DB_NAME", POSTGRES::getDatabaseName);
        registry.add("DB_USER", POSTGRES::getUsername);
        registry.add("DB_PASSWORD", POSTGRES::getPassword);

        // Kafka and downstream HTTP providers are deliberately unreachable.
        // Their syntactically valid production configuration must not make their
        // current availability a startup/readiness prerequisite.
        // Use a documentation-only TEST-NET address: it is a valid numeric IP
        // (so Kafka client address parsing succeeds) but has no reachable broker.
        // Loopback is intentionally forbidden by the production configuration guard.
        registry.add("spring.kafka.bootstrap-servers", () -> "192.0.2.1:9092");
        registry.add("S2_TRANSPORT", () -> "KAFKA");

        registry.add("S1_BASE_URL", () -> "https://s1.unavailable.invalid");
        registry.add("S1_ALLOW_INSECURE_HTTP", () -> "false");
        registry.add("S1_OWNER_JWKS_URI", () -> "");
        registry.add("S1_RECHECK_ENABLED", () -> "false");

        registry.add("S4_RSK_BASE_URL", () -> "https://risk.unavailable.invalid");
        registry.add("S4_RSK_ALLOW_INSECURE_HTTP", () -> "false");
        registry.add("S4_RSK_USERNAME", () -> "s3-test-service");
        registry.add("S4_RSK_PASSWORD", () -> "test-s4-password-not-a-real-secret");
        registry.add("S4_CALLBACK_JWKS_URI",
                () -> "https://risk.unavailable.invalid/.well-known/callback-jwks.json");

        // Production startup now requires the HMAC webhook secret (not the retired Bearer token).
        registry.add("S5_TO_S3_WEBHOOK_SECRET",
                () -> "s5-webhook-test-secret-not-for-production-32chars");
        registry.add("S3_NEIGHBOR_STATUS_BEARER_TOKEN",
                () -> "neighbor-test-status-token-not-a-real-secret");

        registry.add("S2_REST_BASE_URL", () -> "");
        registry.add("S2_REST_SERVICE_TOKEN", () -> "");
    }

    @Test
    void startsAndRemainsReadyWithOnlyItsOwnDatabaseAvailable() throws Exception {
        HttpResponse<String> liveness = get("/health");
        assertEquals(200, liveness.statusCode(), liveness.body());
        assertTrue(liveness.body().contains("\"status\":\"ok\""), liveness.body());

        HttpResponse<String> readiness = get("/ready");
        assertEquals(200, readiness.statusCode(), readiness.body());
        assertTrue(readiness.body().contains("\"db\":\"up\""), readiness.body());
        assertFalse(readiness.body().contains("\"kafka\""), readiness.body());
    }

    private HttpResponse<String> get(String path) throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(5))
                .GET()
                .build();
        return HTTP.send(request, HttpResponse.BodyHandlers.ofString());
    }
}
