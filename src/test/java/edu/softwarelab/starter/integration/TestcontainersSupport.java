package edu.softwarelab.starter.integration;

import org.flywaydb.core.Flyway;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Shared Testcontainers infrastructure for KAN-102 end-to-end tests.
 * <p>
 * Tests extending this class must be annotated with @Testcontainers.
 * Both PostgreSQL and Kafka images are hosted on GHCR.
 */
abstract class TestcontainersSupport {

    static final String POSTGRES_IMAGE =
            "ghcr.io/infrastructure-as-code/postgres:16-alpine";

    static final String KAFKA_IMAGE =
            System.getenv().getOrDefault(
                    "KAFKA_IMAGE",
                    "ghcr.io/itz-ha3san/labbank-kafka:4.4.0"
            );

    @Container
    protected static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>(
                    DockerImageName.parse(POSTGRES_IMAGE)
                            .asCompatibleSubstituteFor("postgres"))
                    .withDatabaseName("kan102_test")
                    .withUsername("kan102_test")
                    .withPassword("kan102_test")
                    // The GHCR image enables SSL-only mode by default.
                    // Tests use an isolated disposable database without TLS.
                    .withEnv("SSL_ONLY", "false")
                    .withUrlParam("sslmode", "disable");

    @Container
    protected static final KafkaContainer KAFKA =
            new KafkaContainer(
                    DockerImageName.parse(KAFKA_IMAGE)
                            .asCompatibleSubstituteFor("apache/kafka"));

    protected static String kafkaBootstrapServers() {
        return KAFKA.getBootstrapServers();
    }

    protected static void migratePostgres() {
        Flyway.configure()
                .dataSource(
                        POSTGRES.getJdbcUrl(),
                        POSTGRES.getUsername(),
                        POSTGRES.getPassword())
                .locations("classpath:db/migration")
                .load()
                .migrate();
    }
}
