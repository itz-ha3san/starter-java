package edu.softwarelab.starter.integration;

import static org.junit.jupiter.api.Assertions.*;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;

import com.fasterxml.jackson.databind.ObjectMapper;
import edu.softwarelab.starter.domain.OutboxRepository;
import edu.softwarelab.starter.domain.S5InquiryRepository;
import edu.softwarelab.starter.domain.S2Transport;
import edu.softwarelab.starter.domain.S2TransportSelectionRepository;
import edu.softwarelab.starter.domain.SagaStepRepository;
import edu.softwarelab.starter.domain.Transfer;
import edu.softwarelab.starter.domain.TransferRepository;
import edu.softwarelab.starter.domain.TransferStatus;
import edu.softwarelab.starter.messaging.MessageEnvelope;
import edu.softwarelab.starter.service.S5InquiryCommandService;
import edu.softwarelab.starter.service.S5InquiryResultService;
import edu.softwarelab.starter.service.S5InquiryScheduler;
import edu.softwarelab.starter.service.SagaCommandService;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
class SagaS5InquiryE2ETest extends TestcontainersSupport {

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
    private S5InquiryRepository inquiries;
    private S2TransportSelectionRepository transportSelections;
    private S5InquiryCommandService inquiryCommands;
    private S5InquiryResultService inquiryResults;
    private S5InquiryScheduler scheduler;

    @BeforeEach
    void setUp() {
        schema = "s3s5inq_" + UUID.randomUUID().toString().replace("-", "");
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
        inquiries = new S5InquiryRepository(jdbc);
        transportSelections = new S2TransportSelectionRepository(jdbc);
        inquiryCommands = new S5InquiryCommandService(inquiries, outbox, mapper);
        inquiryResults = new S5InquiryResultService(transfers, inquiries, commands, mapper, transportSelections);
        scheduler = new S5InquiryScheduler(inquiries, transfers, inquiryCommands, mapper);
    }

    @AfterEach
    void tearDown() {
        if (adminDataSource != null && schema != null)
            new JdbcTemplate(adminDataSource).execute("DROP SCHEMA IF EXISTS \"" + schema + "\" CASCADE");
    }

    @Test
    void authoritativeFailedSnapshotStartsCompensationButDoesNotFinalizeTransfer() {
        Transfer transfer = createExternalTransfer();
        prepareInquiry(transfer);
        MessageEnvelope result = inquiryResult(transfer, "FAILED");

        S5InquiryResultService.Outcome outcome =
                transactions.execute(status -> inquiryResults.receive(result));

        assertEquals(S5InquiryResultService.Outcome.APPLIED, outcome);
        assertEquals("COMPENSATING", status(transfer.id()));

        assertEquals(1, count("""
                SELECT COUNT(*) FROM outbox_messages
                 WHERE aggregate_id = ? AND topic = ?
                """, transfer.id(), SagaCommandService.S2_RELEASE_TOPIC));

        assertEquals("FAILED", jdbc.queryForObject("""
                SELECT decision FROM s5_final_decisions WHERE transfer_id = ?
                """, String.class, transfer.id()));

        assertEquals("COMPLETED", trackingStatus(transfer.id()));
    }

    @Test
    void unknownSnapshotKeepsTransferNonTerminalAndDoesNotReleaseFunds() {
        Transfer transfer = createExternalTransfer();
        prepareInquiry(transfer);
        MessageEnvelope result = inquiryResult(transfer, "UNKNOWN");

        S5InquiryResultService.Outcome outcome =
                transactions.execute(status -> inquiryResults.receive(result));

        assertEquals(S5InquiryResultService.Outcome.APPLIED, outcome);
        assertEquals("CLEARING", status(transfer.id()));
        assertEquals("ACTIVE", trackingStatus(transfer.id()));

        assertEquals(0, count("""
                SELECT COUNT(*) FROM outbox_messages
                 WHERE aggregate_id = ? AND topic = ?
                """, transfer.id(), SagaCommandService.S2_RELEASE_TOPIC));

        assertEquals(0, count("""
                SELECT COUNT(*) FROM s5_final_decisions WHERE transfer_id = ?
                """, transfer.id()));
    }

    @Test
    void notFoundInquiryDoesNotProveFailureAndDoesNotReleaseFunds() {
        Transfer transfer = createExternalTransfer();
        prepareInquiry(transfer);

        MessageEnvelope result = MessageEnvelope.builder()
                .messageId(UUID.randomUUID())
                .schemaVersion("3.0")
                .transactionId(transfer.id())
                .correlationId(transfer.correlationId())
                .causationId(currentInquiryMessageId(transfer.id()))
                .occurredAt(OffsetDateTime.now(ZoneOffset.UTC))
                .producer("S5-STL")
                .messageType("InquireExternalTransferResult.v3")
                .operationId(currentInquiryOperationId(transfer.id()))
                .outcome("REJECTED")
                .error(Map.of(
                        "code", "NOT_FOUND",
                        "retryable", false,
                        "public_message", "No inquiry record found",
                        "problem", Map.of(
                                "type", "https://errors.labbank.example/not-found",
                                "title", "Not Found",
                                "status", 404,
                                "code", "NOT_FOUND",
                                "detail", "The transfer is not currently visible to S5.",
                                "correlation_id", transfer.correlationId().toString())))
                .build();

        S5InquiryResultService.Outcome outcome =
                transactions.execute(status -> inquiryResults.receive(result));

        assertEquals(S5InquiryResultService.Outcome.APPLIED, outcome);
        assertEquals("CLEARING", status(transfer.id()));
        assertEquals("ACTIVE", trackingStatus(transfer.id()));

        assertEquals(0, count("""
                SELECT COUNT(*) FROM outbox_messages
                 WHERE aggregate_id = ? AND topic = ?
                """, transfer.id(), SagaCommandService.S2_RELEASE_TOPIC));

        assertEquals(0, count("""
                SELECT COUNT(*) FROM s5_final_decisions WHERE transfer_id = ?
                """, transfer.id()));
    }

    @Test
    void duplicateFailedInquiryResultCannotCreateAnotherReleaseCommand() {
        Transfer transfer = createExternalTransfer();
        prepareInquiry(transfer);
        MessageEnvelope result = inquiryResult(transfer, "FAILED");

        S5InquiryResultService.Outcome first =
                transactions.execute(status -> inquiryResults.receive(result));

        S5InquiryResultService.Outcome duplicate =
                transactions.execute(status -> inquiryResults.receive(result));

        assertEquals(S5InquiryResultService.Outcome.APPLIED, first);
        assertEquals(S5InquiryResultService.Outcome.DUPLICATE, duplicate);
        assertEquals("COMPENSATING", status(transfer.id()));

        assertEquals(1, count("""
                SELECT COUNT(*) FROM outbox_messages
                 WHERE aggregate_id = ? AND topic = ?
                """, transfer.id(), SagaCommandService.S2_RELEASE_TOPIC));
    }
    @Test
    void schedulerDiscoversMissingS5ResultAndQueuesFirstInquiry() {
        Transfer transfer = createExternalTransfer();
        transfers.save(transfer);
        commands.enqueueExternalTransfer(transfer);

        transactions.execute(status -> {
            scheduler.dispatchDueInquiries();
            return null;
        });

        assertEquals("ACTIVE", trackingStatus(transfer.id()));
        assertEquals(0, count("""
            SELECT attempts FROM s5_inquiry_tracking WHERE transfer_id = ?
            """, transfer.id()));

        jdbc.update("""
            UPDATE s5_inquiry_tracking
               SET next_attempt_at = now() - interval '1 second'
             WHERE transfer_id = ?
            """, transfer.id());

        transactions.execute(status -> {
            scheduler.dispatchDueInquiries();
            return null;
        });

        assertEquals(1, count("""
            SELECT COUNT(*) FROM s5_inquiry_attempts
             WHERE transfer_id = ? AND attempt_no = 1
            """, transfer.id()));

        assertEquals(1, count("""
            SELECT COUNT(*) FROM outbox_messages
             WHERE aggregate_id = ? AND topic = ?
            """, transfer.id(), S5InquiryCommandService.TOPIC));

        assertEquals(1, count("""
            SELECT attempts FROM s5_inquiry_tracking WHERE transfer_id = ?
            """, transfer.id()));
    }


    @Test
    void authoritativeFailedInquiryForRestPinnedTransferDoesNotQueueKafkaRelease() {
        Transfer transfer = createExternalTransfer();
        prepareInquiry(transfer);
        transportSelections.selectOrGet(transfer.id(), S2Transport.REST);

        S5InquiryResultService.Outcome outcome = transactions.execute(
                status -> inquiryResults.receive(inquiryResult(transfer, "FAILED")));

        assertEquals(S5InquiryResultService.Outcome.APPLIED, outcome);
        assertEquals("COMPENSATING", status(transfer.id()));
        assertEquals("FAILED", jdbc.queryForObject(
                "SELECT decision FROM s5_final_decisions WHERE transfer_id = ?", String.class, transfer.id()));
        assertEquals(0, count("""
                SELECT COUNT(*) FROM outbox_messages
                 WHERE aggregate_id = ? AND topic = ?
                """, transfer.id(), SagaCommandService.S2_RELEASE_TOPIC));
        assertEquals("COMPLETED", trackingStatus(transfer.id()));
    }

    @Test
    void authoritativeSettledInquiryForRestPinnedTransferDoesNotQueueKafkaCapture() {
        Transfer transfer = createExternalTransfer();
        prepareInquiry(transfer);
        transportSelections.selectOrGet(transfer.id(), S2Transport.REST);

        S5InquiryResultService.Outcome outcome = transactions.execute(
                status -> inquiryResults.receive(inquiryResult(transfer, "SETTLED")));

        assertEquals(S5InquiryResultService.Outcome.APPLIED, outcome);
        assertEquals("CLEARING", status(transfer.id()));
        assertEquals("SETTLED", jdbc.queryForObject(
                "SELECT decision FROM s5_final_decisions WHERE transfer_id = ?", String.class, transfer.id()));
        assertEquals(0, count("""
                SELECT COUNT(*) FROM outbox_messages
                 WHERE aggregate_id = ? AND topic = ?
                """, transfer.id(), SagaCommandService.S2_CAPTURE_TOPIC));
        assertEquals("COMPLETED", trackingStatus(transfer.id()));
    }

    @Test
    void expiredInquiryTrackingIsEscalatedWithoutFinancialEffect() {
        Transfer transfer = createExternalTransfer();
        prepareInquiry(transfer);

        jdbc.update("""
            UPDATE s5_inquiry_tracking
               SET deadline_at = now() - interval '1 second',
                   next_attempt_at = now() - interval '1 second'
             WHERE transfer_id = ?
            """, transfer.id());

        transactions.execute(status -> {
            scheduler.dispatchDueInquiries();
            return null;
        });

        assertEquals("ESCALATED", trackingStatus(transfer.id()));

        // Escalation is operational only; the transfer remains non-terminal.
        assertEquals("CLEARING", status(transfer.id()));

        assertEquals(1, count("""
            SELECT COUNT(*) FROM transfer_events
             WHERE transfer_id = ? AND event_type = 'S5_INQUIRY_ESCALATED'
            """, transfer.id()));

        assertEquals(0, count("""
            SELECT COUNT(*) FROM outbox_messages
             WHERE aggregate_id = ? AND topic IN (?, ?)
            """, transfer.id(),
                SagaCommandService.S2_RELEASE_TOPIC,
                SagaCommandService.S2_CAPTURE_TOPIC));
    }

    private void prepareInquiry(Transfer transfer) {
        transfers.save(transfer);
        commands.enqueueExternalTransfer(transfer);

        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        inquiries.startTracking(transfer.id(), now);

        inquiryCommands.enqueue(transfer, 1, now.plusSeconds(60));
    }

    private MessageEnvelope inquiryResult(Transfer transfer, String snapshotStatus) {
        return MessageEnvelope.builder()
                .messageId(UUID.randomUUID())
                .schemaVersion("3.0")
                .transactionId(transfer.id())
                .correlationId(transfer.correlationId())
                .causationId(currentInquiryMessageId(transfer.id()))
                .occurredAt(OffsetDateTime.now(ZoneOffset.UTC))
                .producer("S5-STL")
                .messageType("InquireExternalTransferResult.v3")
                .operationId(currentInquiryOperationId(transfer.id()))
                .outcome("APPLIED")
                .data(Map.of(
                        "dest_iban", transfer.destIban(),
                        "amount", transfer.amount(),
                        "currency", transfer.currency(),
                        "external_reference", "S5-REF-" + transfer.id(),
                        "status", snapshotStatus,
                        "updated_at", OffsetDateTime.now(ZoneOffset.UTC).toString()))
                .build();
    }

    private UUID currentInquiryMessageId(UUID transferId) {
        return jdbc.queryForObject("""
                SELECT message_id
                  FROM s5_inquiry_attempts
                 WHERE transfer_id = ?
                 ORDER BY attempt_no DESC
                 LIMIT 1
                """, UUID.class, transferId);
    }

    private UUID currentInquiryOperationId(UUID transferId) {
        return jdbc.queryForObject("""
                SELECT operation_id
                  FROM s5_inquiry_attempts
                 WHERE transfer_id = ?
                 ORDER BY attempt_no DESC
                 LIMIT 1
                """, UUID.class, transferId);
    }

    private Transfer createExternalTransfer() {
        UUID id = UUID.randomUUID();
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
                TransferStatus.CLEARING,
                false,
                "KAN-36 S5 inquiry",
                "kan36-s5-" + id,
                UUID.randomUUID(),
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

    private String status(UUID transferId) {
        return jdbc.queryForObject(
                "SELECT status FROM transfers WHERE id = ?",
                String.class,
                transferId);
    }

    private String trackingStatus(UUID transferId) {
        return jdbc.queryForObject(
                "SELECT status FROM s5_inquiry_tracking WHERE transfer_id = ?",
                String.class,
                transferId);
    }

    private int count(String sql, Object... args) {
        Integer value = jdbc.queryForObject(sql, Integer.class, args);
        return value == null ? 0 : value;
    }
}
