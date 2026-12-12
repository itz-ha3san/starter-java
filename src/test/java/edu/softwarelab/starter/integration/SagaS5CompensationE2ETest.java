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
 * PostgreSQL-backed S5 execution-result integration tests.
 *
 * <p>FAILED is an authoritative Inquiry snapshot status, not a valid
 * ExecuteExternalTransferResult.v3 receipt status. An execution receipt
 * containing FAILED must therefore be rejected without releasing funds.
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

        Flyway.configure()
                .dataSource(dataSource)
                .schemas(schema)
                .defaultSchema(schema)
                .createSchemas(true)
                .locations("classpath:db/migration")
                .load()
                .migrate();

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
        if (adminDataSource != null && schema != null)
            new JdbcTemplate(adminDataSource).execute("DROP SCHEMA IF EXISTS \"" + schema + "\" CASCADE");
    }

    @Test
    void failedExecutionReceiptIsRejectedWithoutStartingCompensation() {
        Transfer transfer = createExternalTransfer();
        transfers.save(transfer);
        commands.enqueueExternalTransfer(transfer);
        MessageEnvelope failed = s5ExecutionResult(transfer, UUID.randomUUID(), "FAILED");

        assertThrows(IllegalArgumentException.class,
                () -> transactions.execute(status -> receive(failed)));

        assertEquals("FUNDS_RESERVED", status(transfer.id()));

        assertEquals(0, count("""
                SELECT COUNT(*) FROM outbox_messages
                 WHERE aggregate_id = ? AND topic = ?
                """, transfer.id(), SagaCommandService.S2_RELEASE_TOPIC));

        assertEquals(0, count("""
                SELECT COUNT(*) FROM saga_steps
                 WHERE transfer_id = ? AND step = 's2-release'
                """, transfer.id()));
    }

    @Test
    void redeliveryOfInvalidFailedExecutionReceiptCannotCreateReleaseCommand() {
        Transfer transfer = createExternalTransfer();
        transfers.save(transfer);
        commands.enqueueExternalTransfer(transfer);
        MessageEnvelope failed = s5ExecutionResult(transfer, UUID.randomUUID(), "FAILED");

        assertThrows(IllegalArgumentException.class,
                () -> transactions.execute(status -> receive(failed)));

        // The failed processing transaction must roll back its inbox insert.
        // Retrying the same invalid event must therefore fail validation again.
        assertThrows(IllegalArgumentException.class,
                () -> transactions.execute(status -> receive(failed)));

        assertEquals("FUNDS_RESERVED", status(transfer.id()));

        assertEquals(0, count("""
                SELECT COUNT(*) FROM outbox_messages
                 WHERE aggregate_id = ? AND topic = ?
                """, transfer.id(), SagaCommandService.S2_RELEASE_TOPIC));

        assertEquals(0, count("""
                SELECT COUNT(*) FROM saga_steps
                 WHERE transfer_id = ? AND step = 's2-release'
                """, transfer.id()));
    }

    @Test
    void rejectedExecutionCommandDoesNotReleaseReservedFunds() {
        Transfer transfer = createExternalTransfer();
        transfers.save(transfer);
        commands.enqueueExternalTransfer(transfer);

        MessageEnvelope rejected = MessageEnvelope.builder()
                .messageId(UUID.randomUUID())
                .schemaVersion("3.0")
                .transactionId(transfer.id())
                .correlationId(transfer.correlationId())
                .causationId(commands.messageId("s5-external-transfer", transfer.id()))
                .occurredAt(OffsetDateTime.now(ZoneOffset.UTC))
                .producer("S5-STL")
                .messageType("ExecuteExternalTransferResult.v3")
                .operationId(commands.operationId("s5-external-transfer", transfer.id()))
                .outcome("REJECTED")
                .error(Map.of(
                        "code", "VALIDATION_ERROR",
                        "message", "The execution command was rejected"))
                .build();

        S5SettlementResultService.Outcome outcome = transactions.execute(status -> receive(rejected));
        assertEquals(S5SettlementResultService.Outcome.APPLIED, outcome);
        assertEquals("FUNDS_RESERVED", status(transfer.id()));

        assertEquals(0, count("""
                SELECT COUNT(*) FROM outbox_messages
                 WHERE aggregate_id = ? AND topic = ?
                """, transfer.id(), SagaCommandService.S2_RELEASE_TOPIC));

        assertEquals(0, count("""
                SELECT COUNT(*) FROM saga_steps
                 WHERE transfer_id = ? AND step = 's2-release'
                """, transfer.id()));
    }

    private S5SettlementResultService.Outcome receive(MessageEnvelope envelope) {
        return settlementResults.receive(envelope.getMessageId(), envelope);
    }

    private MessageEnvelope s5ExecutionResult(Transfer transfer, UUID eventId, String snapshotStatus) {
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
                        "status", snapshotStatus,
                        "updated_at", OffsetDateTime.now(ZoneOffset.UTC).toString()))
                .outcome("APPLIED")
                .build();
    }

    private Transfer createExternalTransfer() {
        UUID id = UUID.randomUUID();
        UUID correlationId = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);

        return new Transfer(
                id,
                "001200456789",
                null,
                "IR123456789012345678901234",
                UUID.randomUUID(),
                null,
                2_500_000L,
                "IRR",
                TransferStatus.FUNDS_RESERVED,
                false,
                "KAN-35 S5 execution result",
                "kan35-s5-" + id,
                correlationId,
                "a".repeat(64),
                "APPROVED",
                10,
                null,
                now,
                now,
                0L,
                UUID.randomUUID(),
                UUID.randomUUID(),
                null,
                null,
                null);
    }

    private String status(UUID id) {
        return jdbc.queryForObject(
                "SELECT status FROM transfers WHERE id = ?",
                String.class,
                id);
    }

    private int count(String sql, Object... args) {
        Integer value = jdbc.queryForObject(sql, Integer.class, args);
        return value == null ? 0 : value;
    }
}
