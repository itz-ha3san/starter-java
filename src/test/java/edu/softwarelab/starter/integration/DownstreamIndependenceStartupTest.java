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
 * PostgreSQL available while Kafka and every optional neighbour integration
 * are unavailable or unconfigured.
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

        // A refused Kafka connection must not block Spring context startup or readiness.
        registry.add("KAFKA_BOOTSTRAP_SERVERS", () -> "127.0.0.1:1");

        // S1, S2 REST, and S4 are intentionally absent in this test.
        registry.add("S1_BASE_URL", () -> "");
        registry.add("NEIGHBOR_BASE_URL", () -> "");
        registry.add("S1_OWNER_JWKS_URI", () -> "");
        registry.add("S1_RECHECK_ENABLED", () -> "false");
        registry.add("S2_TRANSPORT", () -> "REST");
        registry.add("S2_REST_BASE_URL", () -> "");
        registry.add("S2_REST_SERVICE_TOKEN", () -> "");
        registry.add("S4_RSK_BASE_URL", () -> "");
        registry.add("S4_RSK_USERNAME", () -> "");
        registry.add("S4_RSK_PASSWORD", () -> "");
        registry.add("S4_CALLBACK_JWKS_URI", () -> "");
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
