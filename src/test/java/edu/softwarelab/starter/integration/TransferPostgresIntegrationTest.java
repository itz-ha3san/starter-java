package edu.softwarelab.starter.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import edu.softwarelab.starter.domain.OutboxRepository;
import edu.softwarelab.starter.domain.Transfer;
import edu.softwarelab.starter.domain.TransferRepository;
import edu.softwarelab.starter.domain.TransferStatus;
import edu.softwarelab.starter.api.S4ManualRiskDecisionRequest;
import edu.softwarelab.starter.service.S4ManualRiskDecisionService;
import edu.softwarelab.starter.service.S4RiskAssessmentService;
import edu.softwarelab.starter.integration.s4.S4RiskAssessmentClient;
import edu.softwarelab.starter.service.TransferService;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;

import javax.sql.DataSource;
import java.util.Properties;
import java.util.UUID;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.springframework.transaction.support.TransactionTemplate;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Real PostgreSQL integration tests. CI supplies a dedicated PostgreSQL
 * service container; developers can run the tests by setting S3_TEST_DB_URL,
 * S3_TEST_DB_USER and S3_TEST_DB_PASSWORD to a disposable PostgreSQL database.
 *
 * <p>Each test uses and drops only a randomly named schema. Flyway executes the
 * complete migration chain, including the neighbor seed migration. The seed
 * fixtures are checked and then cleared with TRUNCATE so assertions start from
 * deterministic empty tables. This affects only the test schema.
 */
@EnabledIfEnvironmentVariable(named = "S3_TEST_DB_URL", matches = "^jdbc:postgresql:.*")
class TransferPostgresIntegrationTest {

    @Configuration
    @EnableTransactionManagement
    static class TxConfiguration { }

    private String schema;
    private DriverManagerDataSource adminDataSource;
    private AnnotationConfigApplicationContext context;
    private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        String url = System.getenv("S3_TEST_DB_URL");
        String user = System.getenv("S3_TEST_DB_USER");
        String password = System.getenv("S3_TEST_DB_PASSWORD");

        if (url == null || url.isBlank()
                || user == null || user.isBlank()
                || password == null || password.isBlank()) {
            throw new IllegalStateException(
                    "S3_TEST_DB_URL, S3_TEST_DB_USER and S3_TEST_DB_PASSWORD are required");
        }
        if (!url.startsWith("jdbc:postgresql:")) {
            throw new IllegalArgumentException("S3_TEST_DB_URL must point to PostgreSQL");
        }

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
        // demo rows. This detects broken seed migrations without letting demo
        // fixtures contaminate assertions about test-created transfers.
        assertTrue(count("transfers") > 0, "V2 should seed transfer fixtures");
        assertTrue(count("transfer_events") > 0, "V2 should seed transfer event fixtures");

        // Seed data is intentionally retained for running applications, but
        // each integration test needs a deterministic empty starting point.
        // TRUNCATE is scoped to the disposable schema and does not invoke
        // row-level UPDATE/DELETE triggers.
        jdbc.execute("TRUNCATE TABLE transfers RESTART IDENTITY CASCADE");

        assertEquals(0, count("transfers"));
        assertEquals(0, count("transfer_events"));
        assertEquals(0, count("outbox_messages"));
        assertEquals(0, count("idempotency_responses"));
        assertEquals(0, count("review_decisions"));
        assertEquals(0, count("saga_steps"));
        assertEquals(0, count("s5_final_decisions"));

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
    void concurrentRequestsWithSameIdempotencyKeyCommitOnlyOneTransferAndOneOutboxCommand()
            throws Exception {
        TransferService service = context.getBean("normalService", TransferService.class);
        ExecutorService workers = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        String idempotencyKey = "pg-idem-concurrent-1";

        try {
            Future<Transfer> first = workers.submit(() -> {
                ready.countDown();
                if (!start.await(5, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Timed out waiting for concurrent start barrier");
                }
                return service.createTransfer(request(), idempotencyKey, UUID.randomUUID());
            });
            Future<Transfer> second = workers.submit(() -> {
                ready.countDown();
                if (!start.await(5, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Timed out waiting for concurrent start barrier");
                }
                return service.createTransfer(request(), idempotencyKey, UUID.randomUUID());
            });

            assertTrue(ready.await(5, TimeUnit.SECONDS), "both requests must be ready before release");
            start.countDown();

            Transfer firstResult = first.get(10, TimeUnit.SECONDS);
            Transfer secondResult = second.get(10, TimeUnit.SECONDS);

            assertEquals(firstResult.id(), secondResult.id(),
                    "both callers must observe the canonical transfer id");
            assertEquals(firstResult.requestHash(), secondResult.requestHash());
            assertEquals(1, count("transfers"),
                    "the unique idempotency key must allow only one transfer row");
            assertEquals(2, count("transfer_events"),
                    "only one CREATED and one RISK_ASSESSMENT_REQUESTED event may be committed");
            assertEquals(1, count("outbox_messages"),
                    "only one S4 assessment command may be enqueued");
            assertEquals(1, count("idempotency_responses"),
                    "only one immutable response snapshot may be stored");
        } finally {
            start.countDown();
            workers.shutdownNow();
            assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS),
                    "concurrent request workers must terminate");
        }
    }

    @Test
    void appliesS4ManualReviewCallbackOnceAndKeepsDecisionHistoryAppendOnly() {
        TransferService transferService = context.getBean("normalService", TransferService.class);
        Transfer created = transferService.createTransfer(
                request(), "pg-review-idem-1", UUID.randomUUID());

        UUID decisionId = UUID.fromString("0192f5a0-8a11-7b6c-8e4d-1a2b3c4d5e6f");
        UUID deliveryId = UUID.fromString("0192f5a0-7777-7aaa-8bbb-0123456789ab");

        ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
        TransferRepository transferRepository = new TransferRepository(jdbc);
        S4RiskAssessmentService initialRiskService =
                new S4RiskAssessmentService(transferRepository, mapper, 24L);
        TransactionTemplate tx = new TransactionTemplate(
                context.getBean(PlatformTransactionManager.class));

        // Apply the actual S4 initial REVIEW response through the same
        // transactional service called by the REST outbox dispatcher.
        tx.execute(status -> {
            initialRiskService.applyInitialAssessment(
                    new S4RiskAssessmentClient.RiskAssessment(
                            decisionId,
                            created.id(),
                            "REVIEW",
                            OffsetDateTime.now(ZoneOffset.UTC),
                            List.of(new S4RiskAssessmentClient.DecisionReason(
                                    "MANUAL_REVIEW", "Manual operator review required", null, null))));
            return null;
        });
        assertEquals("RISK_MANUAL_REVIEW", jdbc.queryForObject(
                "SELECT status FROM transfers WHERE id = ?", String.class, created.id()));
        assertEquals(decisionId, jdbc.queryForObject(
                "SELECT risk_decision_id FROM transfers WHERE id = ?", UUID.class, created.id()));

        S4ManualRiskDecisionService callbackService =
                new S4ManualRiskDecisionService(transferRepository, mapper);
        S4ManualRiskDecisionRequest callback = new S4ManualRiskDecisionRequest(
                decisionId,
                created.id(),
                "APPROVE",
                OffsetDateTime.now(ZoneOffset.UTC),
                List.of(new S4ManualRiskDecisionRequest.DecisionReason(
                        "MANUAL_APPROVE", "Operator approved after manual review", null, null)));

        S4ManualRiskDecisionService.Outcome first =
                tx.execute(status -> callbackService.receive(
                        created.id(), deliveryId, callback, created.correlationId().toString()));
        S4ManualRiskDecisionService.Outcome retry =
                tx.execute(status -> callbackService.receive(
                        created.id(), deliveryId, callback, created.correlationId().toString()));

        assertEquals(S4ManualRiskDecisionService.Outcome.APPLIED, first);
        assertEquals(S4ManualRiskDecisionService.Outcome.DUPLICATE, retry);
        assertEquals(1, count("review_decisions"));
        assertEquals(4, count("transfer_events"));
        assertEquals("RISK_APPROVED", jdbc.queryForObject(
                "SELECT status FROM transfers WHERE id = ?", String.class, created.id()));
        assertEquals("REVIEW", jdbc.queryForObject(
                "SELECT risk_decision FROM transfers WHERE id = ?", String.class, created.id()));
        assertEquals("APPROVE", jdbc.queryForObject(
                "SELECT decision FROM review_decisions WHERE delivery_id = ?",
                String.class, deliveryId));

        assertThrows(RuntimeException.class, () -> jdbc.update(
                "UPDATE review_decisions SET decision = 'REJECT' WHERE delivery_id = ?",
                deliveryId));
        assertEquals(1, count("review_decisions"),
                "the append-only trigger must reject attempts to mutate a decision");
    }

    @Test
    void postgresAllowsOnlyOneImmutableFinalS5DecisionPerTransfer() {
        TransferService service = context.getBean("normalService", TransferService.class);
        Transfer external = service.createTransfer(
                new TransferService.CreateTransferRequest(
                        "001200456789", null, "IR430120000000000000000001",
                        2_500_000L, "IRR", "S5 final-decision integration"),
                "pg-s5-final-idem-1", UUID.randomUUID());

        TransferRepository repository = new TransferRepository(jdbc);
        UUID firstEvent = UUID.fromString("0192f5a0-8111-7aaa-8bbb-0123456789ab");
        UUID secondEvent = UUID.fromString("0192f5a0-8222-7aaa-8bbb-0123456789ab");
        String payloadHash = "c".repeat(64);

        assertEquals(TransferRepository.S5FinalDecisionRegistration.RECORDED,
                repository.registerS5FinalDecision(
                        external.id(), "SETTLED", firstEvent, payloadHash));
        assertEquals(TransferRepository.S5FinalDecisionRegistration.ALREADY_RECORDED,
                repository.registerS5FinalDecision(
                        external.id(), "SETTLED", secondEvent, "d".repeat(64)));
        assertEquals(TransferRepository.S5FinalDecisionRegistration.CONFLICTING_DECISION,
                repository.registerS5FinalDecision(
                        external.id(), "FAILED", secondEvent, "e".repeat(64)));

        assertEquals(1, count("s5_final_decisions"));
        assertEquals("SETTLED", jdbc.queryForObject(
                "SELECT decision FROM s5_final_decisions WHERE transfer_id = ?",
                String.class, external.id()));
        assertThrows(RuntimeException.class, () -> jdbc.update(
                "UPDATE s5_final_decisions SET decision = 'FAILED' WHERE transfer_id = ?",
                external.id()));
        assertEquals(1, count("s5_final_decisions"));
    }

    @Test
    void postgresRejectsInvalidTransferStatusTransitions() {
        TransferService service = context.getBean("normalService", TransferService.class);
        Transfer created = service.createTransfer(
                request(), "pg-status-guard-1", UUID.randomUUID());

        assertEquals("RISK_CHECKING", jdbc.queryForObject(
                "SELECT status FROM transfers WHERE id = ?", String.class, created.id()));

        // RISK_CHECKING cannot jump directly to a terminal financial outcome.
        assertThrows(RuntimeException.class, () -> jdbc.update(
                "UPDATE transfers SET status = 'SETTLED' WHERE id = ?", created.id()));

        // A transition explicitly allowed by the database graph remains valid.
        assertEquals(1, jdbc.update(
                "UPDATE transfers SET status = 'RISK_APPROVED' WHERE id = ?", created.id()));
        assertEquals("RISK_APPROVED", jdbc.queryForObject(
                "SELECT status FROM transfers WHERE id = ?", String.class, created.id()));
    }

    @Test
    void postgresKeepsOwnerIdentityImmutableFromInsert() {
        TransferService service = context.getBean("normalService", TransferService.class);
        Transfer legacyTransfer = service.createTransfer(
                request(), "pg-owner-null-guard-1", UUID.randomUUID());
        UUID ownerId = UUID.randomUUID();

        // Legacy rows created without an owner remain unowned; owner-aware
        // creation paths must include owner_id in the original INSERT.
        assertThrows(RuntimeException.class, () -> jdbc.update(
                "UPDATE transfers SET owner_id = ? WHERE id = ?", ownerId, legacyTransfer.id()));
        assertNull(jdbc.queryForObject(
                "SELECT owner_id FROM transfers WHERE id = ?", UUID.class, legacyTransfer.id()));

        UUID ownedTransferId = UUID.randomUUID();
        UUID differentOwnerId = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO transfers (
                    id, source_account_number, dest_account_number, amount, currency,
                    status, is_internal, idempotency_key, correlation_id, owner_id
                ) VALUES (?, '001200456789', '001200987654', 1000, 'IRR',
                          'PENDING', TRUE, ?, ?, ?)
                """,
                ownedTransferId, "pg-owner-insert-guard-1", UUID.randomUUID(), ownerId);

        assertThrows(RuntimeException.class, () -> jdbc.update(
                "UPDATE transfers SET owner_id = ? WHERE id = ?", differentOwnerId, ownedTransferId));
        assertEquals(ownerId, jdbc.queryForObject(
                "SELECT owner_id FROM transfers WHERE id = ?", UUID.class, ownedTransferId));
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

    @Test
    void s2CommandsPersistStableOperationAndPayloadThroughTransactionalOutbox() throws Exception {
        int outboxBefore = count("outbox_messages");
        int sagaStepsBefore = count("saga_steps");
        TransferService transferService = context.getBean("normalService", TransferService.class);
        Transfer transfer = transferService.createTransfer(
                request(), "pg-s2-command-idem-1", UUID.randomUUID());

        edu.softwarelab.starter.domain.SagaStepRepository steps =
                new edu.softwarelab.starter.domain.SagaStepRepository(jdbc);
        OutboxRepository outbox = new OutboxRepository(jdbc);
        edu.softwarelab.starter.service.S2CommandPublisher publisher =
                new edu.softwarelab.starter.service.S2CommandPublisher(
                        steps, outbox, new ObjectMapper().findAndRegisterModules());

        TransactionTemplate tx = new TransactionTemplate(
                context.getBean(PlatformTransactionManager.class));
        UUID firstMessageId = tx.execute(status -> publisher.publishHoldFunds(transfer));
        String firstPayload = jdbc.queryForObject(
                "SELECT payload::text FROM outbox_messages WHERE id = ?",
                String.class, firstMessageId);
        UUID firstOperationId = jdbc.queryForObject(
                "SELECT operation_id FROM saga_steps WHERE transfer_id = ? AND step = 's2-hold'",
                UUID.class, transfer.id());

        UUID replayMessageId = tx.execute(status -> publisher.publishHoldFunds(transfer));
        String replayPayload = jdbc.queryForObject(
                "SELECT payload::text FROM outbox_messages WHERE id = ?",
                String.class, replayMessageId);
        UUID replayOperationId = jdbc.queryForObject(
                "SELECT operation_id FROM saga_steps WHERE transfer_id = ? AND step = 's2-hold'",
                UUID.class, transfer.id());

        assertEquals(firstMessageId, replayMessageId);
        assertEquals(firstOperationId, replayOperationId);
        assertEquals(firstPayload, replayPayload);
        assertEquals(outboxBefore + 2, count("outbox_messages"));
        assertEquals(sagaStepsBefore + 1, count("saga_steps"));

        tx.execute(status -> { publisher.publishExecuteInternalTransfer(transfer); return null; });
        tx.execute(status -> { publisher.publishCaptureFunds(transfer); return null; });
        tx.execute(status -> { publisher.publishReleaseFunds(transfer); return null; });
        tx.execute(status -> { publisher.publishReverseTransfer(transfer); return null; });
        tx.execute(status -> { publisher.publishInquireLedgerOperation(transfer); return null; });

        assertEquals(outboxBefore + 7, count("outbox_messages"));
        assertEquals(sagaStepsBefore + 6, count("saga_steps"));

        var command = new ObjectMapper().readTree(firstPayload);
        assertEquals("3.0", command.path("schema_version").asText());
        assertEquals("HoldFunds.v3", command.path("message_type").asText());
        assertEquals(firstOperationId.toString(), command.path("operation_id").asText());
        assertEquals("001200456789", command.path("data").path("src_account_id").asText());
        assertEquals(2_500_000L, command.path("data").path("amount").asLong());
        assertEquals("IRR", command.path("data").path("currency").asText());

        steps.recordResult(transfer.id(), "s2-hold", "PENDING", "{}");
        steps.recordFailure(transfer.id(), "s2-hold", "retryable delivery failure");
        var persistedStep = steps.find(transfer.id(), "s2-hold").orElseThrow();
        assertEquals("PENDING", persistedStep.status());
        assertEquals(1, persistedStep.attempts());
        assertEquals("retryable delivery failure", persistedStep.lastError());
    }

}
