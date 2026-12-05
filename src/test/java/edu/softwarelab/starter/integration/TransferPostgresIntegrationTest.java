package edu.softwarelab.starter.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import edu.softwarelab.starter.domain.OutboxRepository;
import edu.softwarelab.starter.domain.Transfer;
import edu.softwarelab.starter.domain.TransferRepository;
import edu.softwarelab.starter.domain.TransferStatus;
import edu.softwarelab.starter.service.TransferService;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import javax.sql.DataSource;
import java.util.Properties;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Real PostgreSQL integration tests backed by an isolated Testcontainers
 * database. Each test uses a randomly named schema and drops only that schema.
 *
 * <p>Flyway runs the complete migration chain, including the neighbor seed
 * migration. The seed data is verified and then removed with TRUNCATE so tests
 * start with deterministic empty tables. TRUNCATE does not invoke the
 * row-level append-only UPDATE/DELETE triggers installed on audit tables.
 *
 * <p>When Docker is unavailable (for example, on a developer workstation),
 * this class is skipped rather than failing unrelated unit tests. CI runners
 * have Docker and therefore execute these tests as part of Maven verify.
 */
@Testcontainers(disabledWithoutDocker = true)
class TransferPostgresIntegrationTest {

    @Container
    private static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>("postgres:16-alpine");

    @Configuration
    @EnableTransactionManagement
    static class TxConfiguration { }

    private String schema;
    private DriverManagerDataSource adminDataSource;
    private AnnotationConfigApplicationContext context;
    private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        String url = POSTGRES.getJdbcUrl();
        String user = POSTGRES.getUsername();
        String password = POSTGRES.getPassword();

        schema = "s3test_" + UUID.randomUUID().toString().replace("-", "");
        adminDataSource = new DriverManagerDataSource(url, user, password);

        DriverManagerDataSource testDataSource = new DriverManagerDataSource(url, user, password);
        Properties props = new Properties();
        props.setProperty("currentSchema", schema);
        testDataSource.setConnectionProperties(props);

        Flyway.configure()
                .dataSource(testDataSource)
                .schemas(schema)
                .defaultSchema(schema)
                .createSchemas(true)
                .locations("classpath:db/migration")
                .load()
                .migrate();

        jdbc = new JdbcTemplate(testDataSource);

        // Verify that the complete V1/V2 migration chain ran before clearing
        // demo rows. This catches broken seed migrations without letting the
        // demo fixtures contaminate assertions about test-created transfers.
        assertTrue(count("transfers") > 0, "V2 should seed transfer fixtures");
        assertTrue(count("transfer_events") > 0, "V2 should seed transfer event fixtures");

        // Seed data is intentionally retained for running applications, but
        // every integration test needs a deterministic empty starting point.
        // PostgreSQL TRUNCATE bypasses row-level DELETE triggers and cascades
        // to the dependent tables inside this test-only schema.
        jdbc.execute("TRUNCATE TABLE transfers RESTART IDENTITY CASCADE");

        assertEquals(0, count("transfers"));
        assertEquals(0, count("transfer_events"));
        assertEquals(0, count("outbox_messages"));
        assertEquals(0, count("idempotency_responses"));

        context = new AnnotationConfigApplicationContext();
        context.register(TxConfiguration.class);
        context.registerBean(DataSource.class, () -> testDataSource);
        context.registerBean(PlatformTransactionManager.class,
                () -> new DataSourceTransactionManager(testDataSource));
        context.registerBean("normalService", TransferService.class,
                () -> service(new OutboxRepository(jdbc)));
        context.registerBean("failureService", TransferService.class,
                () -> service(new OutboxRepository(jdbc) {
                    @Override
                    public void enqueue(UUID id, UUID aggregateId, String topic, String key, String payload) {
                        super.enqueue(id, aggregateId, topic, key, payload);
                        throw new IllegalStateException("injected failure after outbox insert");
                    }
                }));
        context.refresh();
    }

    private TransferService service(OutboxRepository outbox) {
        return new TransferService(new TransferRepository(jdbc), outbox,
                new ObjectMapper().findAndRegisterModules());
    }

    @AfterEach
    void tearDown() {
        if (context != null) {
            context.close();
        }
        if (adminDataSource != null && schema != null) {
            new JdbcTemplate(adminDataSource)
                    .execute("DROP SCHEMA IF EXISTS \"" + schema + "\" CASCADE");
        }
    }

    private TransferService.CreateTransferRequest request() {
        return new TransferService.CreateTransferRequest(
                "001200456789", "001200987654", null, 2_500_000L, "IRR", "integration");
    }

    private long count(String table) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
        return count == null ? 0L : count.longValue();
    }

    @Test
    void createsAndReplaysOneTransferWithOneOutboxMessage() {
        TransferService service = context.getBean("normalService", TransferService.class);
        Transfer first = service.createTransfer(request(), "pg-idem-1", UUID.randomUUID());
        Transfer replay = service.createTransfer(request(), "pg-idem-1", UUID.randomUUID());

        assertEquals(first.id(), replay.id());
        assertEquals(TransferStatus.RISK_CHECKING, first.status());
        assertEquals(1, count("transfers"));
        assertEquals(2, count("transfer_events"));
        assertEquals(1, count("outbox_messages"));
        assertEquals(1, count("idempotency_responses"));
    }

    @Test
    void rollsBackTransferEventsAndOutboxWhenFailureOccursAfterOutboxInsert() {
        TransferService service = context.getBean("failureService", TransferService.class);

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> service.createTransfer(request(), "pg-rollback-1", UUID.randomUUID()));

        assertEquals("injected failure after outbox insert", failure.getMessage());
        assertEquals(0, count("transfers"));
        assertEquals(0, count("transfer_events"));
        assertEquals(0, count("outbox_messages"));
        assertEquals(0, count("idempotency_responses"));
    }
}
