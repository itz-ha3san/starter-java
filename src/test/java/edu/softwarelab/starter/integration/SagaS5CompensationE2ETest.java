package edu.softwarelab.starter.integration;

import static org.junit.jupiter.api.Assertions.*;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;

import com.fasterxml.jackson.databind.ObjectMapper;
import edu.softwarelab.starter.domain.*;
import edu.softwarelab.starter.messaging.MessageEnvelope;
import edu.softwarelab.starter.service.S2CommandPublisher;
import edu.softwarelab.starter.service.S2SettlementResultService;
import edu.softwarelab.starter.service.S5SettlementResultService;
import edu.softwarelab.starter.service.SagaCommandService;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * PostgreSQL-backed S5 failure/compensation integration tests.
 * Verifies that a failed S5 settlement remains COMPENSATING until S2
 * definitively confirms RELEASED.
 */
@Testcontainers
class SagaS5CompensationE2ETest extends TestcontainersSupport {

    private String schema;
    private DriverManagerDataSource adminDataSource;
    private DriverManagerDataSource dataSource;
    private JdbcTemplate jdbc;
    private TransactionTemplate transactions;
    private ObjectMapper mapper;
    private TransferRepository transfers;
    private OutboxRepository outbox;
    private SagaStepRepository steps;
    private SagaCommandService commands;
    private S5SettlementResultService settlementResults;

    @BeforeEach
    void setUp() {
        schema = "s3s5e2e_" + UUID.randomUUID().toString().replace("-", "");
        adminDataSource = new DriverManagerDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        dataSource = new DriverManagerDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        Properties properties = new Properties();
        properties.setProperty("currentSchema", schema);
        dataSource.setConnectionProperties(properties);

        Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema)
                .createSchemas(true).locations("classpath:db/migration").load().migrate();

        jdbc = new JdbcTemplate(dataSource);
        transactions = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        mapper = new ObjectMapper().findAndRegisterModules();
        transfers = new TransferRepository(jdbc);
        outbox = new OutboxRepository(jdbc);
        steps = new SagaStepRepository(jdbc);
        commands = new SagaCommandService(outbox, steps, mapper);
        settlementResults = new S5SettlementResultService(transfers, commands, mapper);
    }

    @AfterEach
    void tearDown() {
        if (adminDataSource != null && schema != null) {
            new JdbcTemplate(adminDataSource)
                    .execute("DROP SCHEMA IF EXISTS \"" + schema + "\" CASCADE");
        }
    }

    @Test
    void definitiveS5FailureStartsReleaseAndWaitsForS2Confirmation() {
        Transfer transfer = createExternalTransfer();
        transfers.save(transfer);
        commands.enqueueExternalTransfer(transfer);

        MessageEnvelope failed = s5Failure(transfer, UUID.randomUUID());

        S5SettlementResultService.Outcome outcome = transactions.execute(status ->
                receive(failed));

        assertEquals(S5SettlementResultService.Outcome.APPLIED, outcome);
        assertEquals("COMPENSATING", status(transfer.id()));

        assertEquals(1, count("""
                SELECT COUNT(*) FROM outbox_messages
                 WHERE aggregate_id = ? AND topic = ?
                """, transfer.id(), SagaCommandService.S2_RELEASE_TOPIC));
        assertEquals(1, count("""
                SELECT COUNT(*) FROM saga_steps
                 WHERE transfer_id = ? AND step = 's2-release'
                """, transfer.id()));

        // S5 failure alone must not mark the transfer terminal.
        assertNotEquals("FAILED", status(transfer.id()));
        assertEquals("PENDING", jdbc.queryForObject("""
                SELECT status FROM saga_steps
                 WHERE transfer_id = ? AND step = 's2-release'
                """, String.class, transfer.id()));
    }

    @Test
    void duplicateS5FailureDoesNotCreateAnotherReleaseCommand() {
        Transfer transfer = createExternalTransfer();
        transfers.save(transfer);
        commands.enqueueExternalTransfer(transfer);
        MessageEnvelope failed = s5Failure(transfer, UUID.randomUUID());

        transactions.executeWithoutResult(status -> receive(failed));
        S5SettlementResultService.Outcome duplicate = transactions.execute(status ->
                receive(failed));

        assertEquals(S5SettlementResultService.Outcome.DUPLICATE, duplicate);
        assertEquals("COMPENSATING", status(transfer.id()));
        assertEquals(1, count("""
                SELECT COUNT(*) FROM outbox_messages
                 WHERE aggregate_id = ? AND topic = ?
                """, transfer.id(), SagaCommandService.S2_RELEASE_TOPIC));
    }

    @Test
    void s2ReleaseConfirmationFinalizesS5FailureExactlyOnce() {
        Transfer transfer = createExternalTransfer();
        transfers.save(transfer);
        commands.enqueueExternalTransfer(transfer);

        MessageEnvelope failed = s5Failure(transfer, UUID.randomUUID());
        transactions.executeWithoutResult(status -> receive(failed));

        assertEquals("COMPENSATING", status(transfer.id()));

        S2CommandPublisher s2Commands = new S2CommandPublisher(steps, outbox, mapper);
        S2SettlementResultService s2Results = new S2SettlementResultService(
                transfers, steps, commands, s2Commands, mapper);

        MessageEnvelope released = MessageEnvelope.builder()
                .messageId(UUID.randomUUID())
                .schemaVersion("3.0")
                .transactionId(transfer.id())
                .correlationId(transfer.correlationId())
                .causationId(commands.messageId("s2-release", transfer.id()))
                .occurredAt(OffsetDateTime.now(ZoneOffset.UTC))
                .producer("S2-LDG")
                .messageType("ReleaseFundsResult.v3")
                .operationId(commands.operationId("s2-release", transfer.id()))
                .data(Map.of("status", "RELEASED"))
                .outcome("APPLIED")
                .build();

        transactions.executeWithoutResult(status -> s2Results.apply(released));

        assertEquals("FAILED", status(transfer.id()));
        assertEquals(1, count("""
                SELECT COUNT(*) FROM outbox_messages
                 WHERE aggregate_id = ? AND topic = ?
                """, transfer.id(), SagaCommandService.S2_RELEASE_TOPIC));
        assertEquals(1, count("""
                SELECT COUNT(*) FROM s2_result_inbox
                 WHERE message_id = ?
                """, released.getMessageId()));

        // Redelivery of the same S2 result must not apply another release effect.
        transactions.executeWithoutResult(status -> s2Results.apply(released));

        assertEquals("FAILED", status(transfer.id()));
        assertEquals(1, count("""
                SELECT COUNT(*) FROM outbox_messages
                 WHERE aggregate_id = ? AND topic = ?
                """, transfer.id(), SagaCommandService.S2_RELEASE_TOPIC));
        assertEquals(1, count("""
                SELECT COUNT(*) FROM s2_result_inbox
                 WHERE message_id = ?
                """, released.getMessageId()));
    }

    private S5SettlementResultService.Outcome receive(MessageEnvelope envelope) {
        return settlementResults.receive(envelope.getMessageId(), envelope);
    }

    private MessageEnvelope s5Failure(Transfer transfer, UUID eventId) {
        return MessageEnvelope.builder()
                .messageId(eventId)
                .schemaVersion("3.0")
                .transactionId(transfer.id())
                .correlationId(transfer.correlationId())
                .causationId(commands.messageId("s5-external-transfer", transfer.id()))
                .occurredAt(OffsetDateTime.now(ZoneOffset.UTC))
                .producer("S5-STL")
                .messageType("ExecuteExternalTransferResult.v3")
                .operationId(commands.operationId("s5-external-transfer", transfer.id()))
                .data(Map.of(
                        "dest_iban", transfer.destIban(),
                        "amount", transfer.amount(),
                        "currency", transfer.currency(),
                        "external_reference", "S5-REF-" + transfer.id(),
                        "status", "FAILED",
                        "updated_at", OffsetDateTime.now(ZoneOffset.UTC).toString()))
                .outcome("APPLIED")
                .build();
    }

    private Transfer createExternalTransfer() {
        UUID id = UUID.randomUUID();
        UUID correlationId = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        return new Transfer(id, "001200456789", null, "IR123456789012345678901234",
                UUID.randomUUID(), null, 2_500_000L, "IRR",
                TransferStatus.FUNDS_RESERVED, false, "KAN-102 S5 compensation",
                "kan102-s5-" + id, correlationId, "a".repeat(64),
                "APPROVED", 10, null, now, now, 0L,
                UUID.randomUUID(), UUID.randomUUID(), null, null, null);
    }

    private String status(UUID id) {
        return jdbc.queryForObject("SELECT status FROM transfers WHERE id = ?",
                String.class, id);
    }

    private int count(String sql, Object... args) {
        Integer value = jdbc.queryForObject(sql, Integer.class, args);
        return value == null ? 0 : value;
    }
}
