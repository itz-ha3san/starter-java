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
 * Verifies that a restarted S5 result processor reuses persisted capture
 * command state and ignores redelivery of an already processed event.
 */
@Testcontainers
class SagaS5CompensationRecoveryE2ETest extends TestcontainersSupport {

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

    @BeforeEach
    void setUp() {
        schema = "s3s5rec_" + UUID.randomUUID().toString().replace("-", "");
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
    }

    @AfterEach
    void tearDown() {
        if (adminDataSource != null && schema != null)
            new JdbcTemplate(adminDataSource).execute("DROP SCHEMA IF EXISTS \"" + schema + "\" CASCADE");
    }

    @Test
    void restartedProcessorReusesPersistedCaptureCommandAndIgnoresRedelivery() {
        Transfer transfer = createExternalTransfer();
        transfers.save(transfer);
        commands.enqueueExternalTransfer(transfer);
        MessageEnvelope settled = s5SettledResult(transfer, UUID.randomUUID());
        S5SettlementResultService firstInstance = new S5SettlementResultService(transfers, commands, mapper);

        S5SettlementResultService.Outcome first = transactions.execute(status ->
                firstInstance.receive(settled.getMessageId(), settled));

        assertEquals(S5SettlementResultService.Outcome.APPLIED, first);
        assertEquals("CLEARING", status(transfer.id()));

        UUID captureMessageId = commands.messageId("s2-capture", transfer.id());

        String firstPayload = jdbc.queryForObject("""
                SELECT payload::text
                  FROM outbox_messages
                 WHERE id = ?
                """, String.class, captureMessageId);

        String firstStepPayload = jdbc.queryForObject("""
                SELECT command_payload::text
                  FROM saga_steps
                 WHERE transfer_id = ? AND step = 's2-capture'
                """, String.class, transfer.id());

        UUID firstOperationId = jdbc.queryForObject("""
                SELECT operation_id
                  FROM saga_steps
                 WHERE transfer_id = ? AND step = 's2-capture'
                """, UUID.class, transfer.id());

        assertEquals(1, count("""
                SELECT COUNT(*) FROM outbox_messages
                 WHERE aggregate_id = ? AND topic = ?
                """, transfer.id(), SagaCommandService.S2_CAPTURE_TOPIC));

        // Recreate service objects to model process restart.
        // All durable state remains in PostgreSQL.
        SagaCommandService restartedCommands = new SagaCommandService(outbox, steps, mapper);
        S5SettlementResultService restartedInstance = new S5SettlementResultService(transfers, restartedCommands, mapper);

        S5SettlementResultService.Outcome redelivery = transactions.execute(status ->
                restartedInstance.receive(settled.getMessageId(), settled));

        assertEquals(S5SettlementResultService.Outcome.DUPLICATE, redelivery);
        assertEquals("CLEARING", status(transfer.id()));

        assertEquals(1, count(
                "SELECT COUNT(*) FROM outbox_messages WHERE id = ?",
                captureMessageId));

        assertEquals(1, count("""
                SELECT COUNT(*) FROM outbox_messages
                 WHERE aggregate_id = ? AND topic = ?
                """, transfer.id(), SagaCommandService.S2_CAPTURE_TOPIC));

        assertEquals(0, count("""
                SELECT COUNT(*) FROM outbox_messages
                 WHERE aggregate_id = ? AND topic = ?
                """, transfer.id(), SagaCommandService.S2_RELEASE_TOPIC));

        assertEquals(firstPayload, jdbc.queryForObject("""
                SELECT payload::text
                  FROM outbox_messages
                 WHERE id = ?
                """, String.class, captureMessageId));

        assertEquals(firstStepPayload, jdbc.queryForObject("""
                SELECT command_payload::text
                  FROM saga_steps
                 WHERE transfer_id = ? AND step = 's2-capture'
                """, String.class, transfer.id()));

        assertEquals(firstOperationId, jdbc.queryForObject("""
                SELECT operation_id
                  FROM saga_steps
                 WHERE transfer_id = ? AND step = 's2-capture'
                """, UUID.class, transfer.id()));
    }

    private MessageEnvelope s5SettledResult(Transfer transfer, UUID eventId) {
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
                        "status", "SETTLED",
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
                "KAN-35 S5 recovery",
                "kan35-s5-recovery-" + id,
                correlationId,
                "b".repeat(64),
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
