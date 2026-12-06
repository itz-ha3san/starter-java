package edu.softwarelab.starter.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import edu.softwarelab.starter.domain.OutboxRepository;
import edu.softwarelab.starter.domain.Transfer;
import edu.softwarelab.starter.domain.TransferRepository;
import edu.softwarelab.starter.domain.TransferStatus;
import edu.softwarelab.starter.domain.TransferEvent;
import edu.softwarelab.starter.domain.TransferEventType;
import edu.softwarelab.starter.api.S4ManualRiskDecisionRequest;
import edu.softwarelab.starter.service.S4ManualRiskDecisionService;
import edu.softwarelab.starter.service.S4RiskAssessmentService;
import edu.softwarelab.starter.integration.s4.S4RiskAssessmentClient;
import edu.softwarelab.starter.service.TransferService;
import edu.softwarelab.starter.service.RiskAssessmentTimeoutService;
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
    void riskTimeoutAndReviewExpiryAreAtomicAndNeverIssueFinancialCommands() {
        TransferRepository repository = new TransferRepository(jdbc);
        ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);

        UUID timedOutId = UUID.randomUUID();
        OffsetDateTime requestTime = now.minusMinutes(2);
        Transfer timedOut = deadlineFixture(
                timedOutId, "pg-risk-timeout-1", TransferStatus.RISK_CHECKING,
                requestTime, null, null, null);
        repository.save(timedOut);
        repository.saveEvent(new TransferEvent(
                UUID.randomUUID(), timedOutId, TransferEventType.RISK_ASSESSMENT_REQUESTED,
                "{}", requestTime));

        UUID expiredId = UUID.randomUUID();
        UUID initialDecisionId = UUID.randomUUID();
        Transfer expired = deadlineFixture(
                expiredId, "pg-review-expired-1", TransferStatus.RISK_MANUAL_REVIEW,
                now.minusDays(2), initialDecisionId, "MANUAL_REVIEW", now.minusSeconds(1));
        repository.save(expired);

        RiskAssessmentTimeoutService timeoutService =
                new RiskAssessmentTimeoutService(repository, mapper, 10, 24, 50);
        TransactionTemplate tx = new TransactionTemplate(
                context.getBean(PlatformTransactionManager.class));
        RiskAssessmentTimeoutService.SweepResult result =
                tx.execute(status -> timeoutService.sweepAt(now));

        assertEquals(new RiskAssessmentTimeoutService.SweepResult(1, 1), result);
        assertEquals("RISK_MANUAL_REVIEW", jdbc.queryForObject(
                "SELECT status FROM transfers WHERE id = ?", String.class, timedOutId));
        assertEquals("RISK_TIMEOUT", jdbc.queryForObject(
                "SELECT review_reason FROM transfers WHERE id = ?", String.class, timedOutId));
        OffsetDateTime timeoutDeadline = jdbc.queryForObject(
                "SELECT review_deadline_at FROM transfers WHERE id = ?",
                OffsetDateTime.class, timedOutId);
        assertTrue(timeoutDeadline.isAfter(now.plusHours(23)));

        assertEquals("FAILED", jdbc.queryForObject(
                "SELECT status FROM transfers WHERE id = ?", String.class, expiredId));
        assertEquals("REVIEW_EXPIRED", jdbc.queryForObject(
                "SELECT failure_reason FROM transfers WHERE id = ?", String.class, expiredId));
        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM transfer_events
                 WHERE transfer_id = ? AND event_type = 'RISK_ASSESSMENT_TIMEOUT'
                """, Integer.class, timedOutId));
        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM transfer_events
                 WHERE transfer_id = ? AND event_type = 'RISK_REVIEW_EXPIRED'
                """, Integer.class, expiredId));
        assertEquals(0, count("saga_steps"),
                "timeouts and review expiry must not create financial Saga steps");
        assertEquals(0, count("outbox_messages"),
                "timeouts and review expiry must not enqueue Hold/Release or other financial commands");

        // A late automated S4 answer cannot revive a transfer already moved to
        // manual review by the timeout sweep.
        S4RiskAssessmentService riskService = new S4RiskAssessmentService(repository, mapper, 24L);
        UUID lateDecisionId = UUID.randomUUID();
        tx.execute(status -> {
            riskService.applyInitialAssessment(new S4RiskAssessmentClient.RiskAssessment(
                    lateDecisionId, timedOutId, "APPROVE", now.minusSeconds(1), List.of()));
            return null;
        });
        assertEquals("RISK_MANUAL_REVIEW", jdbc.queryForObject(
                "SELECT status FROM transfers WHERE id = ?", String.class, timedOutId));
        assertNull(jdbc.queryForObject(
                "SELECT risk_decision_id FROM transfers WHERE id = ?", UUID.class, timedOutId));
    }

    @Test
    void riskTimeoutClaimSkipsRowsAlreadyLockedByAnotherWorker() throws Exception {
        TransferRepository repository = new TransferRepository(jdbc);
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        OffsetDateTime requestTime = now.minusMinutes(2);
        UUID transferId = UUID.randomUUID();
        repository.save(deadlineFixture(
                transferId, "pg-risk-timeout-lock-1", TransferStatus.RISK_CHECKING,
                requestTime, null, null, null));
        repository.saveEvent(new TransferEvent(
                UUID.randomUUID(), transferId, TransferEventType.RISK_ASSESSMENT_REQUESTED,
                "{}", requestTime));

        TransactionTemplate tx = new TransactionTemplate(
                context.getBean(PlatformTransactionManager.class));
        CountDownLatch rowLocked = new CountDownLatch(1);
        CountDownLatch releaseLock = new CountDownLatch(1);
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            Future<?> lockHolder = worker.submit(() -> tx.execute(status -> {
                repository.findByIdForUpdate(transferId).orElseThrow();
                rowLocked.countDown();
                try {
                    if (!releaseLock.await(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("test did not release row lock in time");
                    }
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(ex);
                }
                return null;
            }));
            assertTrue(rowLocked.await(5, TimeUnit.SECONDS), "worker must acquire the row lock");
            List<Transfer> claimed = tx.execute(status ->
                    repository.lockTimedOutRiskChecks(now.minusSeconds(10), 50));
            assertTrue(claimed.isEmpty(),
                    "a concurrent timeout worker must skip a transfer already locked elsewhere");
            releaseLock.countDown();
            lockHolder.get(5, TimeUnit.SECONDS);
        } finally {
            releaseLock.countDown();
            worker.shutdownNow();
            assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    private Transfer deadlineFixture(UUID id, String idempotencyKey, TransferStatus status,
                                     OffsetDateTime createdAt, UUID decisionId,
                                     String reviewReason, OffsetDateTime reviewDeadline) {
        boolean manualReview = status == TransferStatus.RISK_MANUAL_REVIEW;
        return new Transfer(
                id,
                "001200456789",
                "001200987654",
                null,
                UUID.randomUUID(),
                UUID.randomUUID(),
                1000L,
                "IRR",
                status,
                true,
                "deadline integration test",
                idempotencyKey,
                UUID.randomUUID(),
                "e".repeat(64),
                manualReview ? "REVIEW" : null,
                null,
                null,
                createdAt,
                createdAt,
                0L,
                null,
                decisionId,
                reviewReason,
                reviewDeadline,
                null);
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
}
