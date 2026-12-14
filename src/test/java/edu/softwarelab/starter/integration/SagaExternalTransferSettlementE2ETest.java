package edu.softwarelab.starter.integration;

import static org.junit.jupiter.api.Assertions.*;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.RepeatedTest;

import com.fasterxml.jackson.databind.ObjectMapper;
import edu.softwarelab.starter.domain.OutboxRepository;
import edu.softwarelab.starter.domain.S5InquiryRepository;
import edu.softwarelab.starter.domain.SagaStepRepository;
import edu.softwarelab.starter.domain.Transfer;
import edu.softwarelab.starter.domain.TransferRepository;
import edu.softwarelab.starter.domain.TransferStatus;
import edu.softwarelab.starter.messaging.MessageEnvelope;
import edu.softwarelab.starter.service.S2CommandPublisher;
import edu.softwarelab.starter.service.S2SettlementResultService;
import edu.softwarelab.starter.service.S5InquiryCommandService;
import edu.softwarelab.starter.service.S5InquiryResultService;
import edu.softwarelab.starter.service.S5SettlementResultService;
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
class SagaExternalTransferSettlementE2ETest extends TestcontainersSupport {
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
    private S2CommandPublisher s2Commands;

    private S2SettlementResultService s2Results;
    private S5SettlementResultService s5Results;

    private S5InquiryRepository inquiries;
    private S5InquiryCommandService inquiryCommands;
    private S5InquiryResultService inquiryResults;

    @BeforeEach
    void setUp() {
        schema = "s3external_" + UUID.randomUUID().toString().replace("-", "");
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
        s2Commands = new S2CommandPublisher(steps, outbox, mapper);
        s2Results = new S2SettlementResultService(transfers, steps, commands, s2Commands, mapper);
        s5Results = new S5SettlementResultService(transfers, commands, mapper);
        inquiries = new S5InquiryRepository(jdbc);
        inquiryCommands = new S5InquiryCommandService(inquiries, outbox, mapper);
        inquiryResults = new S5InquiryResultService(transfers, inquiries, commands, mapper);
    }

    @AfterEach
    void tearDown() {
        if (adminDataSource != null && schema != null)
            new JdbcTemplate(adminDataSource).execute("DROP SCHEMA IF EXISTS \"" + schema + "\" CASCADE");
    }

    @Test
    void externalTransferSettlesOnlyAfterS2ConfirmsCapture() {
        Transfer transfer = createExternalTransfer();

        transactions.executeWithoutResult(status -> {
            transfers.save(transfer);
            commands.enqueueExternalTransfer(transfer);
        });

        MessageEnvelope settledResult = s5ExecutionResult(transfer, "SETTLED");

        S5SettlementResultService.Outcome s5Outcome = transactions.execute(status ->
                s5Results.receive(settledResult.getMessageId(), settledResult));

        assertEquals(S5SettlementResultService.Outcome.APPLIED, s5Outcome);

        // S5 settlement alone must not finalize the S3 transfer.
        assertEquals("CLEARING", status(transfer.id()));

        assertEquals(1, count("SELECT COUNT(*) FROM outbox_messages " + "WHERE aggregate_id = ? AND topic = ?",
                transfer.id(), SagaCommandService.S2_CAPTURE_TOPIC));

        MessageEnvelope captureResult = s2Result(transfer, "s2-capture", "CaptureFundsResult.v3",
                Map.of("status", "CAPTURED"));

        transactions.executeWithoutResult(status -> s2Results.apply(captureResult));

        assertEquals("SETTLED", status(transfer.id()));

        assertEquals(1, count("SELECT COUNT(*) FROM transfer_events " +
                "WHERE transfer_id = ? AND event_type = 'FUNDS_CAPTURED'", transfer.id()));

        assertEquals(1, count("SELECT COUNT(*) FROM transfer_events " +
                "WHERE transfer_id = ? AND event_type = 'TRANSFER_SETTLED'", transfer.id()));
    }

    @Test
    void externalTransferFailsOnlyAfterS2ConfirmsRelease() {
        Transfer transfer = createExternalTransfer();
        prepareInquiry(transfer);
        MessageEnvelope failedSnapshot = s5InquiryResult(transfer, "FAILED");

        S5InquiryResultService.Outcome inquiryOutcome = transactions.execute(
                status -> inquiryResults.receive(failedSnapshot));

        assertEquals(S5InquiryResultService.Outcome.APPLIED, inquiryOutcome);

        // An authoritative S5 failure starts compensation,
        // but does not finalize the transfer yet.
        assertEquals("COMPENSATING", status(transfer.id()));

        assertEquals(1, count("SELECT COUNT(*) FROM outbox_messages " + "WHERE aggregate_id = ? AND topic = ?",
                        transfer.id(), SagaCommandService.S2_RELEASE_TOPIC));

        MessageEnvelope releaseResult = s2Result(transfer, "s2-release", "ReleaseFundsResult.v3",
                Map.of("status", "RELEASED"));

        transactions.executeWithoutResult(status -> s2Results.apply(releaseResult));
        assertEquals("FAILED", status(transfer.id()));

        assertEquals(1, count("SELECT COUNT(*) FROM transfer_events " +
                        "WHERE transfer_id = ? AND event_type = 'FUNDS_RELEASED'",
                        transfer.id()));

        assertEquals(1, count("SELECT COUNT(*) FROM transfer_events " +
                "WHERE transfer_id = ? AND event_type = 'TRANSFER_FAILED'",
                transfer.id()));
    }

    @Test
    void externalTransferSettlesOnlyAfterInquiryAndS2ConfirmCapture() {
        Transfer transfer = createExternalTransfer();
        prepareInquiry(transfer);

        MessageEnvelope settledSnapshot = s5InquiryResult(transfer, "SETTLED");

        S5InquiryResultService.Outcome inquiryOutcome = transactions.execute(
                status -> inquiryResults.receive(settledSnapshot));

        assertEquals(S5InquiryResultService.Outcome.APPLIED, inquiryOutcome);

        // An authoritative Inquiry SETTLED snapshot queues CaptureFunds,
        // but S3 must wait for S2's confirmation.
        assertEquals("CLEARING", status(transfer.id()));

        assertEquals(1, count("SELECT COUNT(*) FROM outbox_messages WHERE aggregate_id = ? AND topic = ?",
                transfer.id(), SagaCommandService.S2_CAPTURE_TOPIC));

        assertEquals(0, count("SELECT COUNT(*) FROM outbox_messages WHERE aggregate_id = ? AND topic = ?",
                transfer.id(), SagaCommandService.S2_RELEASE_TOPIC));

        MessageEnvelope captureResult = s2Result(transfer, "s2-capture", "CaptureFundsResult.v3",
                Map.of("status", "CAPTURED"));

        transactions.executeWithoutResult(
                status -> s2Results.apply(captureResult));

        assertEquals("SETTLED", status(transfer.id()));

        assertEquals(1, count("SELECT COUNT(*) FROM transfer_events " +
                "WHERE transfer_id = ? AND event_type = 'FUNDS_CAPTURED'", transfer.id()));

        assertEquals(1, count("SELECT COUNT(*) FROM transfer_events " +
                "WHERE transfer_id = ? AND event_type = 'TRANSFER_SETTLED'", transfer.id()));
    }

    @Test
    void primaryKeyCollisionWithAnotherSagaStepDoesNotReturnUnrelatedRow() {
        Transfer target = createExternalTransfer();
        Transfer other = createExternalTransfer();

        transactions.executeWithoutResult(tx -> {
            transfers.save(target);
            transfers.save(other);
        });

        UUID conflictingId = UUID.nameUUIDFromBytes(("labbank-saga-step:s2-hold:" + target.id())
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        UUID otherOperationId = UUID.nameUUIDFromBytes(("labbank-saga-operation:different-step:" + other.id())
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));

        jdbc.update("""
            INSERT INTO saga_steps (id, transfer_id, step, operation_id, status)
            VALUES (?, ?, 'different-step', ?, 'PENDING')
            """, conflictingId, other.id(), otherOperationId);

        assertThrows(IllegalStateException.class,
                () -> transactions.execute(tx -> steps.ensureStep(target.id(), "s2-hold")));

        assertEquals(1, count(
                "SELECT COUNT(*) FROM saga_steps WHERE id = ? AND transfer_id = ? AND step = 'different-step'",
                conflictingId, other.id()));

        assertEquals(0, count(
                "SELECT COUNT(*) FROM saga_steps WHERE transfer_id = ? AND step = 's2-hold'",
                target.id()));
    }

    @RepeatedTest(20)
    void concurrentSagaStepCreationConvergesOnOneOperationId() throws Exception {
        Transfer transfer = createExternalTransfer();
        transactions.executeWithoutResult(status -> transfers.save(transfer));

        int requestCount = 10;
        ExecutorService workers = Executors.newFixedThreadPool(requestCount);
        CountDownLatch ready = new CountDownLatch(requestCount);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<SagaStepRepository.SagaStep>> futures = new ArrayList<>();

        try {
            for (int i = 0; i < requestCount; i++) {
                futures.add(workers.submit(() -> {
                    ready.countDown();
                    if (!start.await(10, TimeUnit.SECONDS))
                        throw new IllegalStateException("Timed out waiting for concurrent start");
                    return transactions.execute(status -> steps.ensureStep(transfer.id(), "s2-hold"));
                }));
            }

            assertTrue(ready.await(10, TimeUnit.SECONDS));
            start.countDown();

            List<SagaStepRepository.SagaStep> results = new ArrayList<>();
            for (Future<SagaStepRepository.SagaStep> future : futures)
                results.add(future.get(20, TimeUnit.SECONDS));

            SagaStepRepository.SagaStep canonical = results.get(0);
            for (SagaStepRepository.SagaStep result : results) {
                assertEquals(canonical.id(), result.id());
                assertEquals(canonical.operationId(), result.operationId());
            }

            assertEquals(1, count(
                    "SELECT COUNT(*) FROM saga_steps WHERE transfer_id = ? AND step = 's2-hold'",
                    transfer.id()));
            assertEquals(canonical.operationId(), jdbc.queryForObject(
                    "SELECT operation_id FROM saga_steps WHERE transfer_id = ? AND step = 's2-hold'",
                    UUID.class, transfer.id()));
        } finally {
            start.countDown();
            workers.shutdownNow();
            assertTrue(workers.awaitTermination(10, TimeUnit.SECONDS));
        }
    }

    @RepeatedTest(20)
    void concurrentSettledAndRejectedS5ResultsCreateOnlyOneCapture() throws Exception {
        Transfer transfer = createExternalTransfer();
        transactions.executeWithoutResult(status -> {
            transfers.save(transfer);
            commands.enqueueExternalTransfer(transfer);
        });

        List<MessageEnvelope> events = new ArrayList<>();
        for (int i = 0; i < 5; i++)
            events.add(s5ExecutionResult(transfer, "SETTLED"));
        for (int i = 0; i < 5; i++)
            events.add(s5RejectedExecutionResult(transfer));

        ExecutorService workers = Executors.newFixedThreadPool(10);
        CountDownLatch ready = new CountDownLatch(10);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<S5SettlementResultService.Outcome>> futures = new ArrayList<>();

        try {
            for (MessageEnvelope event : events) {
                futures.add(workers.submit(() -> {
                    ready.countDown();
                    if (!start.await(10, TimeUnit.SECONDS))
                        throw new IllegalStateException("Timed out waiting for concurrent start");
                    return transactions.execute(status -> s5Results.receive(event.getMessageId(), event));
                }));
            }

            assertTrue(ready.await(10, TimeUnit.SECONDS));
            start.countDown();

            for (Future<S5SettlementResultService.Outcome> future : futures) {
                S5SettlementResultService.Outcome outcome = future.get(20, TimeUnit.SECONDS);
                assertTrue(outcome == S5SettlementResultService.Outcome.APPLIED
                        || outcome == S5SettlementResultService.Outcome.IGNORED);
            }

            assertEquals(10, count(
                    "SELECT COUNT(*) FROM processed_events WHERE consumer_name = 'S5' AND transfer_id = ?",
                    transfer.id()));
            assertEquals(1, count(
                    "SELECT COUNT(*) FROM s5_final_decisions WHERE transfer_id = ?", transfer.id()));
            assertEquals("SETTLED", jdbc.queryForObject(
                    "SELECT decision FROM s5_final_decisions WHERE transfer_id = ?",
                    String.class, transfer.id()));

            assertEquals(1, count(
                    "SELECT COUNT(*) FROM outbox_messages WHERE aggregate_id = ? AND topic = ?",
                    transfer.id(), SagaCommandService.S2_CAPTURE_TOPIC));
            assertEquals(0, count(
                    "SELECT COUNT(*) FROM outbox_messages WHERE aggregate_id = ? AND topic = ?",
                    transfer.id(), SagaCommandService.S2_RELEASE_TOPIC));
            assertEquals(1, count(
                    "SELECT COUNT(*) FROM transfer_events WHERE transfer_id = ? AND event_type = 'FUNDS_CAPTURE_REQUESTED'",
                    transfer.id()));

            // Per the S3/S2 contract, S5 settlement alone does not finalize S3.
            assertEquals("CLEARING", status(transfer.id()));

            MessageEnvelope captureResult = s2Result(
                    transfer, "s2-capture", "CaptureFundsResult.v3", Map.of("status", "CAPTURED"));
            transactions.executeWithoutResult(tx -> s2Results.apply(captureResult));

            assertEquals("SETTLED", status(transfer.id()));
            assertEquals(1, count(
                    "SELECT COUNT(*) FROM transfer_events WHERE transfer_id = ? AND event_type = 'TRANSFER_SETTLED'",
                    transfer.id()));
        } finally {
            start.countDown();
            workers.shutdownNow();
            assertTrue(workers.awaitTermination(10, TimeUnit.SECONDS));
        }
    }

    private void prepareInquiry(Transfer transfer) {
        transactions.executeWithoutResult(status -> {
            transfers.save(transfer);
            commands.enqueueExternalTransfer(transfer);
            OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);

            inquiries.startTracking(transfer.id(), now);
            inquiryCommands.enqueue(transfer, 1, now.plusSeconds(60));
        });
    }

    private MessageEnvelope s5ExecutionResult(Transfer transfer, String snapshotStatus) {
        return MessageEnvelope.builder()
                .messageId(UUID.randomUUID())
                .schemaVersion("3.0")
                .transactionId(transfer.id())
                .correlationId(transfer.correlationId())
                .causationId(commands.messageId(
                        "s5-external-transfer", transfer.id()))
                .occurredAt(OffsetDateTime.now(ZoneOffset.UTC))
                .producer("S5-STL")
                .messageType("ExecuteExternalTransferResult.v3")
                .operationId(commands.operationId(
                        "s5-external-transfer", transfer.id()))
                .outcome("APPLIED")
                .data(Map.of(
                        "dest_iban", transfer.destIban(),
                        "amount", transfer.amount(),
                        "currency", transfer.currency(),
                        "external_reference", "S5-EXEC-" + transfer.id(),
                        "status", snapshotStatus,
                        "updated_at", OffsetDateTime.now(ZoneOffset.UTC).toString()))
                .build();
    }

    private MessageEnvelope s5RejectedExecutionResult(Transfer transfer) {
        return MessageEnvelope.builder()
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
                .error(Map.of("code", "REJECTED", "message", "S5 execution attempt rejected"))
                .build();
    }

    private MessageEnvelope s5InquiryResult(Transfer transfer, String snapshotStatus) {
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
                        "external_reference", "S5-INQ-" + transfer.id(),
                        "status", snapshotStatus,
                        "updated_at", OffsetDateTime.now(ZoneOffset.UTC).toString()))
                .build();
    }

    private MessageEnvelope s2Result(Transfer transfer, String step, String messageType, Map<String, Object> data) {
        return MessageEnvelope.builder()
                .messageId(UUID.randomUUID())
                .schemaVersion("3.0")
                .transactionId(transfer.id())
                .correlationId(transfer.correlationId())
                .causationId(commands.messageId(step, transfer.id()))
                .occurredAt(OffsetDateTime.now(ZoneOffset.UTC))
                .producer("S2-LDG")
                .messageType(messageType)
                .operationId(commands.operationId(step, transfer.id()))
                .outcome("APPLIED")
                .data(data)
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
                "KAN-37 external settlement",
                "kan37-external-" + id,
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
        return jdbc.queryForObject("SELECT status FROM transfers WHERE id = ?", String.class, transferId);
    }

    private int count(String sql, Object... args) {
        Integer value = jdbc.queryForObject(sql, Integer.class, args);
        return value == null ? 0 : value;
    }
}
