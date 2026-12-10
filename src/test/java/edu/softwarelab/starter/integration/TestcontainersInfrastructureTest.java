package edu.softwarelab.starter.integration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Smoke tests proving that the GHCR-backed PostgreSQL and Kafka containers
 * can start and are usable before the business-flow tests are added.
 */
@Testcontainers
class TestcontainersInfrastructureTest extends TestcontainersSupport {

    @Test
    void postgresStartsAndAllFlywayMigrationsCanBeApplied() throws Exception {
        migratePostgres();

        try (Connection connection = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(),
                POSTGRES.getUsername(),
                POSTGRES.getPassword());
             Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery(
                     "SELECT to_regclass('public.transfers')")) {

            assertTrue(result.next());
            assertEquals(
                    "transfers",
                    result.getString(1),
                    "Flyway should create the core transfers table in the Testcontainers database");
        }
    }

    @Test
    void kafkaStartsAndAcceptsTopicAdministrationRequests() throws Exception {
        try (AdminClient admin = AdminClient.create(Map.of(
                AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG,
                kafkaBootstrapServers()))) {

            var nodes = admin.describeCluster()
                    .nodes()
                    .get(30, TimeUnit.SECONDS);
            assertFalse(nodes.isEmpty(), "Kafka should expose at least one broker node");

            String topicName = "kan102-infrastructure-" + UUID.randomUUID();
            admin.createTopics(List.of(new NewTopic(topicName, 1, (short) 1)))
                    .all()
                    .get(30, TimeUnit.SECONDS);

            assertTrue(
                    admin.listTopics().names().get(30, TimeUnit.SECONDS).contains(topicName),
                    "Kafka should create and list a topic through its advertised listener");
        }
    }
}

