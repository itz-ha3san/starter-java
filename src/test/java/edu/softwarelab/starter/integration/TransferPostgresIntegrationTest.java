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
import edu.softwarelab.starter.integration.s1.S1TransferRecheckClient;
import edu.softwarelab.starter.integration.s1.S1TransferRecheckService;
import edu.softwarelab.starter.service.S4ManualRiskDecisionTransactionService;
import edu.softwarelab.starter.service.TransferService;
import edu.softwarelab.starter.service.RiskAssessmentTimeoutService;
import edu.softwarelab.starter.service.TransferHistoryFilter;
import edu.softwarelab.starter.service.TransferHistoryPage;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Testcontainers;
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
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.springframework.transaction.support.TransactionTemplate;

import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.RepeatedTest;

/**
 * PostgreSQL integration tests backed by the shared GHCR-based Testcontainers
 * infrastructure.
 *
 * <p>Each test uses and drops only a randomly named schema. Flyway executes the
 * complete migration chain, including the neighbor seed migration. The seed
 * fixtures are checked and then cleared with TRUNCATE so assertions start from
 * deterministic empty tables. This affects only the test schema.
 */
@Testcontainers
class TransferPostgresIntegrationTest extends TestcontainersSupport {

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

        DriverManagerDataSource testDataSource =
                new DriverManagerDataSource(url, user, password);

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

        // Verify that V15 removes V2's historical demo rows so fresh and staging
        // databases start without synthetic transfers while preserving V2's checksum.
        assertEquals(0, count("transfers"), "V15 should remove V2 demo transfer fixtures");
        assertEquals(0, count("transfer_events"), "V15 should remove V2 demo transfer event fixtures");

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
        assertEquals(0, count("s2_result_inbox"));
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

    @RepeatedTest(20)
    void tenConcurrentRequestsWithSameIdempotencyKeyCommitOnlyOneTransferAndOneOutboxCommand() throws Exception {
        TransferService service = context.getBean("normalService", TransferService.class);
        int requestCount = 10;
        String idempotencyKey = "pg-idem-concurrent-10";
        ExecutorService workers = Executors.newFixedThreadPool(requestCount);
        CountDownLatch ready = new CountDownLatch(requestCount);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Transfer>> futures = new java.util.ArrayList<>();

        try {
            for (int i = 0; i < requestCount; i++) {
                futures.add(workers.submit(() -> {
                    ready.countDown();
                    if (!start.await(10, TimeUnit.SECONDS))
                        throw new IllegalStateException("Timed out waiting for concurrent start barrier");
                    return service.createTransfer(request(), idempotencyKey, UUID.randomUUID());
                }));
            }

            assertTrue(ready.await(10, TimeUnit.SECONDS), "all ten requests must be ready before release");
            start.countDown();

            List<Transfer> results = new java.util.ArrayList<>();
            for (Future<Transfer> future : futures)
                results.add(future.get(20, TimeUnit.SECONDS));

            Transfer canonical = results.get(0);
            for (Transfer result : results) {
                assertEquals(canonical.id(), result.id(), "all callers must receive the canonical transfer id");
                assertEquals(canonical.requestHash(), result.requestHash(),
                        "all callers must observe the same request fingerprint");
            }

            assertEquals(1, count("transfers"), "only one transfer row may be committed");
            assertEquals(2, count("transfer_events"), "only CREATED and RISK_ASSESSMENT_REQUESTED may be recorded");
            assertEquals(1, count("outbox_messages"), "only one risk-assessment command may be enqueued");
            assertEquals(1, count("idempotency_responses"), "only one response snapshot may be stored");
        } finally {
            start.countDown();
            workers.shutdownNow();
            assertTrue(workers.awaitTermination(10, TimeUnit.SECONDS), "all concurrent request workers must terminate");
        }
    }

    @Test
    void outboxFirstAttemptTimestampIsStableAcrossRetries() {
        TransferRepository transferRepository = new TransferRepository(jdbc);
        Transfer transfer = deadlineFixture(
                UUID.randomUUID(), "pg-outbox-first-attempt", TransferStatus.PENDING,
                OffsetDateTime.now(ZoneOffset.UTC), null, null, null);
        transferRepository.save(transfer);

        UUID outboxId = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO outbox_messages (
                    id, aggregate_id, topic, message_key, payload, status, attempts, available_at
                ) VALUES (?, ?, 'http.s4.risk-assessments', ?, '{}'::jsonb, 'PENDING', 0, now())
                """, outboxId, transfer.id(), UUID.randomUUID().toString());

        OutboxRepository outbox = new OutboxRepository(jdbc);
        TransactionTemplate tx = new TransactionTemplate(
                context.getBean(PlatformTransactionManager.class));
        Integer firstClaimCount = tx.execute(status -> outbox.claimBatch(10).size());
        assertEquals(Integer.valueOf(1), firstClaimCount);
        assertNull(jdbc.queryForObject(
                "SELECT first_attempted_at FROM outbox_messages WHERE id = ?",
                OffsetDateTime.class, outboxId),
                "claiming a batch alone must not start the remote response timeout");

        assertTrue(outbox.markDispatchStarted(outboxId, 1));
        OffsetDateTime firstAttempt = jdbc.queryForObject(
                "SELECT first_attempted_at FROM outbox_messages WHERE id = ?",
                OffsetDateTime.class, outboxId);
        assertNotNull(firstAttempt);

        jdbc.update("""
                UPDATE outbox_messages
                   SET status = 'PENDING', locked_until = NULL, available_at = now()
                 WHERE id = ?
                """, outboxId);
        Integer retryClaimCount = tx.execute(status -> outbox.claimBatch(10).size());
        assertEquals(Integer.valueOf(1), retryClaimCount);
        assertTrue(outbox.markDispatchStarted(outboxId, 2));

        OffsetDateTime retryAttempt = jdbc.queryForObject(
                "SELECT first_attempted_at FROM outbox_messages WHERE id = ?",
                OffsetDateTime.class, outboxId);
        assertEquals(firstAttempt, retryAttempt,
                "retries must not reset the S4 response timeout clock");
    }

    @Test
    void failedS2ReleaseRetriesAreTrackedAndEscalatedWithoutDroppingTheCommand() {
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        UUID transferId = UUID.randomUUID();
        TransferRepository transfers = new TransferRepository(jdbc);
        transfers.save(deadlineFixture(
                transferId, "pg-compensation-retry-" + transferId,
                TransferStatus.COMPENSATING, now, null, null, null));

        TransactionTemplate tx = new TransactionTemplate(
                context.getBean(PlatformTransactionManager.class));
        edu.softwarelab.starter.domain.SagaStepRepository steps =
                new edu.softwarelab.starter.domain.SagaStepRepository(jdbc);
        tx.execute(status -> {
            steps.ensureStep(transferId, "s2-release");
            return null;
        });

        UUID messageId = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO outbox_messages (
                    id, aggregate_id, topic, message_key, payload, status, attempts, available_at
                ) VALUES (?, ?, 'lab.s3.s2.command.funds.release.v3', ?, '{}'::jsonb,
                          'PENDING', 0, now())
                """, messageId, transferId, transferId.toString());

        OutboxRepository outbox = new OutboxRepository(jdbc);
        for (int attempt = 1; attempt <= 5; attempt++) {
            jdbc.update("""
                    UPDATE outbox_messages
                       SET status = 'PENDING', available_at = now(), locked_until = NULL
                     WHERE id = ?
                    """, messageId);
            Integer claimed = tx.execute(status -> outbox.claimBatch(10).size());
            assertEquals(Integer.valueOf(1), claimed, "the failed financial command must remain retryable");

            tx.executeWithoutResult(status -> outbox.markFailed(messageId, "Kafka broker unavailable"));

            assertEquals("PENDING", jdbc.queryForObject(
                    "SELECT status FROM outbox_messages WHERE id = ?", String.class, messageId));
            assertEquals(attempt, jdbc.queryForObject(
                    "SELECT attempts FROM saga_steps WHERE transfer_id = ? AND step = 's2-release'",
                    Integer.class, transferId));
            assertEquals("Kafka broker unavailable", jdbc.queryForObject(
                    "SELECT last_error FROM saga_steps WHERE transfer_id = ? AND step = 's2-release'",
                    String.class, transferId));
            assertEquals("COMPENSATING", jdbc.queryForObject(
                    "SELECT status FROM transfers WHERE id = ?", String.class, transferId));
        }

        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM transfer_events
                 WHERE transfer_id = ? AND event_type = 'COMPENSATION_STUCK'
                """, Integer.class, transferId),
                "crossing the fifth failed Release delivery must create one operator escalation event");
        assertTrue(jdbc.queryForObject("""
                SELECT payload->>'action' = 'OPERATOR_REVIEW_REQUIRED'
                   AND payload->>'retry_policy' = 'CONTINUE_WITH_EXPONENTIAL_BACKOFF'
                  FROM transfer_events
                 WHERE transfer_id = ? AND event_type = 'COMPENSATION_STUCK'
                """, Boolean.class, transferId));

        // A stale duplicate failure callback is fenced by PROCESSING status and
        // cannot inflate the saga retry count or emit a second escalation event.
        tx.executeWithoutResult(status -> outbox.markFailed(messageId, "duplicate stale failure"));
        assertEquals(5, jdbc.queryForObject(
                "SELECT attempts FROM saga_steps WHERE transfer_id = ? AND step = 's2-release'",
                Integer.class, transferId));
        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM transfer_events
                 WHERE transfer_id = ? AND event_type = 'COMPENSATION_STUCK'
                """, Integer.class, transferId));
        assertEquals("PENDING", jdbc.queryForObject(
                "SELECT status FROM outbox_messages WHERE id = ?", String.class, messageId));
    }

    @Test
    void s4TimeoutStaysUnknownWhileOnlyExplicitReviewCanExpireAndNoFinancialCommandIsIssued() {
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

        jdbc.update("""
                INSERT INTO outbox_messages (
                    id, aggregate_id, topic, message_key, payload, status, attempts,
                    first_attempted_at
                ) VALUES (?, ?, 'http.s4.risk-assessments', ?, '{}'::jsonb, 'PROCESSING', 1, ?)
                """, UUID.randomUUID(), timedOutId, UUID.randomUUID().toString(), requestTime);

        // A PENDING request not yet claimed by OutboxDispatcher has no first
        // attempt timestamp and must not be observed as a response timeout.
        UUID notDispatchedId = UUID.randomUUID();
        repository.save(deadlineFixture(
                notDispatchedId, "pg-risk-not-dispatched", TransferStatus.RISK_CHECKING,
                requestTime, null, null, null));
        repository.saveEvent(new TransferEvent(
                UUID.randomUUID(), notDispatchedId, TransferEventType.RISK_ASSESSMENT_REQUESTED,
                "{}", requestTime));
        jdbc.update("""
                INSERT INTO outbox_messages (
                    id, aggregate_id, topic, message_key, payload, status, attempts,
                    first_attempted_at
                ) VALUES (?, ?, 'http.s4.risk-assessments', ?, '{}'::jsonb, 'PENDING', 0, NULL)
                """, UUID.randomUUID(), notDispatchedId, UUID.randomUUID().toString());

        UUID expiredId = UUID.randomUUID();
        UUID initialDecisionId = UUID.randomUUID();
        Transfer expired = deadlineFixture(
                expiredId, "pg-review-expired-1", TransferStatus.RISK_MANUAL_REVIEW,
                now.minusDays(2), initialDecisionId, "MANUAL_REVIEW", now.minusSeconds(1));
        repository.save(expired);

        RiskAssessmentTimeoutService timeoutService =
                new RiskAssessmentTimeoutService(repository, mapper, 10, 50);
        TransactionTemplate tx = new TransactionTemplate(
                context.getBean(PlatformTransactionManager.class));
        RiskAssessmentTimeoutService.SweepResult result =
                tx.execute(status -> timeoutService.sweepAt(now));

        assertEquals(new RiskAssessmentTimeoutService.SweepResult(1, 1), result);
        assertEquals("RISK_CHECKING", jdbc.queryForObject(
                "SELECT status FROM transfers WHERE id = ?", String.class, timedOutId),
                "a transport timeout is UNKNOWN; it must not create an S4 human-review case");
        assertEquals("RISK_CHECKING", jdbc.queryForObject(
                "SELECT status FROM transfers WHERE id = ?", String.class, notDispatchedId),
                "a queued but not-yet-dispatched S4 request must not time out");
        assertNull(jdbc.queryForObject(
                "SELECT review_reason FROM transfers WHERE id = ?", String.class, timedOutId));
        assertNull(jdbc.queryForObject(
                "SELECT review_deadline_at FROM transfers WHERE id = ?", OffsetDateTime.class, timedOutId));

        assertEquals("FAILED", jdbc.queryForObject(
                "SELECT status FROM transfers WHERE id = ?", String.class, expiredId));
        assertEquals("REVIEW_EXPIRED", jdbc.queryForObject(
                "SELECT failure_reason FROM transfers WHERE id = ?", String.class, expiredId));
        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM transfer_events
                 WHERE transfer_id = ? AND event_type = 'RISK_ASSESSMENT_TIMEOUT'
                """, Integer.class, timedOutId));
        assertTrue(jdbc.queryForObject("""
                SELECT payload->>'next_status' = 'RISK_CHECKING'
                   AND payload->>'review_created' = 'false'
                   AND payload->>'recovery_action' = 'RETRY_OUTBOX_WITH_SAME_IDEMPOTENCY_KEY'
                   AND payload->>'financial_action' = 'NONE'
                  FROM transfer_events
                 WHERE transfer_id = ? AND event_type = 'RISK_ASSESSMENT_TIMEOUT'
                """, Boolean.class, timedOutId));
        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM transfer_events
                 WHERE transfer_id = ? AND event_type = 'RISK_REVIEW_EXPIRED'
                """, Integer.class, expiredId));

        // The persisted observation makes later scheduler sweeps idempotent.
        RiskAssessmentTimeoutService.SweepResult secondSweep =
                tx.execute(status -> timeoutService.sweepAt(now.plusSeconds(5)));
        assertEquals(new RiskAssessmentTimeoutService.SweepResult(0, 0), secondSweep);
        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM transfer_events
                 WHERE transfer_id = ? AND event_type = 'RISK_ASSESSMENT_TIMEOUT'
                """, Integer.class, timedOutId));

        assertEquals(0, count("saga_steps"),
                "timeouts and review expiry must not create financial Saga steps");
        assertEquals(2, jdbc.queryForObject("""
                SELECT COUNT(*) FROM outbox_messages
                 WHERE topic = 'http.s4.risk-assessments'
                """, Integer.class),
                "both S4 assessment requests are retained in the outbox");
        assertEquals(0, jdbc.queryForObject("""
                SELECT COUNT(*) FROM outbox_messages
                 WHERE topic <> 'http.s4.risk-assessments'
                """, Integer.class),
                "timeouts and review expiry must not enqueue financial commands");

        // A delayed but valid S4 answer remains applicable because the timeout
        // observer did not turn the transfer into a fake manual-review state.
        S4RiskAssessmentService riskService = new S4RiskAssessmentService(repository, mapper, 24L);
        UUID lateDecisionId = UUID.randomUUID();
        tx.execute(status -> {
            riskService.applyInitialAssessment(new S4RiskAssessmentClient.RiskAssessment(
                    lateDecisionId, timedOutId, "APPROVE", now.minusSeconds(1), List.of()));
            return null;
        });
        assertEquals("RISK_APPROVED", jdbc.queryForObject(
                "SELECT status FROM transfers WHERE id = ?", String.class, timedOutId));
        assertEquals(lateDecisionId, jdbc.queryForObject(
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
        jdbc.update("""
                INSERT INTO outbox_messages (
                    id, aggregate_id, topic, message_key, payload, status, attempts,
                    first_attempted_at
                ) VALUES (?, ?, 'http.s4.risk-assessments', ?, '{}'::jsonb, 'PROCESSING', 1, ?)
                """, UUID.randomUUID(), transferId, UUID.randomUUID().toString(), requestTime);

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
        assertEquals("MANUAL_REVIEW", jdbc.queryForObject(
                "SELECT review_reason FROM transfers WHERE id = ?", String.class, created.id()));

        OffsetDateTime reviewDeadline = jdbc.queryForObject(
                "SELECT review_deadline_at FROM transfers WHERE id = ?",
                OffsetDateTime.class, created.id());
        assertNotNull(reviewDeadline);
        assertTrue(reviewDeadline.isAfter(OffsetDateTime.now(ZoneOffset.UTC).plusHours(23)),
                "manual-review deadline must be set using the configured S3-owned timeout");

        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM saga_steps WHERE transfer_id = ?", Integer.class, created.id()),
                "manual review must not start a financial Saga step before human approval");
        assertEquals(1, count("outbox_messages"),
                "only the initial S4 risk-assessment request may be queued before approval");

        S1TransferRecheckService localRecheckService = new S1TransferRecheckService(
                org.mockito.Mockito.mock(S1TransferRecheckClient.class), false);
        S4ManualRiskDecisionTransactionService decisionTransactionService =
                new S4ManualRiskDecisionTransactionService(transferRepository, mapper);
        S4ManualRiskDecisionService callbackService = new S4ManualRiskDecisionService(
                transferRepository, localRecheckService, decisionTransactionService);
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
    void postgresRejectsMutationOfPersistedTransferIntent() {
        TransferService service = context.getBean("normalService", TransferService.class);
        Transfer created = service.createTransfer(
                request(), "pg-transfer-intent-immutable-1", UUID.randomUUID());

        assertThrows(RuntimeException.class, () -> jdbc.update(
                "UPDATE transfers SET amount = amount + 1 WHERE id = ?", created.id()));
        assertThrows(RuntimeException.class, () -> jdbc.update(
                "UPDATE transfers SET source_account_number = '001200111111' WHERE id = ?", created.id()));
        assertThrows(RuntimeException.class, () -> jdbc.update(
                "UPDATE transfers SET dest_account_number = '001200222222' WHERE id = ?", created.id()));
        assertThrows(RuntimeException.class, () -> jdbc.update(
                "UPDATE transfers SET source_account_id = ? WHERE id = ?", UUID.randomUUID(), created.id()));
        assertThrows(RuntimeException.class, () -> jdbc.update(
                "UPDATE transfers SET dest_account_id = ? WHERE id = ?", UUID.randomUUID(), created.id()));
        assertThrows(RuntimeException.class, () -> jdbc.update(
                "UPDATE transfers SET currency = 'USD' WHERE id = ?", created.id()));
        assertThrows(RuntimeException.class, () -> jdbc.update(
                "UPDATE transfers SET idempotency_key = 'changed-key' WHERE id = ?", created.id()));
        assertThrows(RuntimeException.class, () -> jdbc.update(
                "UPDATE transfers SET correlation_id = ? WHERE id = ?", UUID.randomUUID(), created.id()));
        assertThrows(RuntimeException.class, () -> jdbc.update(
                "UPDATE transfers SET created_at = now() + interval '1 day' WHERE id = ?", created.id()));

        assertEquals(created.amount(), jdbc.queryForObject(
                "SELECT amount FROM transfers WHERE id = ?", Long.class, created.id()));
        assertEquals(created.destAccountNumber(), jdbc.queryForObject(
                "SELECT dest_account_number FROM transfers WHERE id = ?", String.class, created.id()));
    }

    @Test
    void postgresIncrementsVersionAndRejectsStaleStatusUpdates() {
        TransferService service = context.getBean("normalService", TransferService.class);
        Transfer created = service.createTransfer(
                request(), "pg-transfer-version-1", UUID.randomUUID());
        TransferRepository repository = new TransferRepository(jdbc);
        Transfer before = repository.findById(created.id()).orElseThrow();

        assertTrue(repository.updateStatus(
                created.id(), TransferStatus.RISK_APPROVED, before.version()));

        Transfer after = repository.findById(created.id()).orElseThrow();
        assertEquals(before.version() + 1, after.version());
        assertFalse(after.updatedAt().isBefore(before.updatedAt()));

        // A stale worker must not overwrite the newer lifecycle state.
        assertFalse(repository.updateStatus(
                created.id(), TransferStatus.FAILED, before.version()));
        Transfer unchanged = repository.findById(created.id()).orElseThrow();
        assertEquals(TransferStatus.RISK_APPROVED, unchanged.status());
        assertEquals(after.version(), unchanged.version());
    }

    @Test
    void historyUsesUuidTieBreakerAndExcludesRowsInsertedAfterTheCursor() {
        TransferRepository repository = new TransferRepository(jdbc);
        TransferService service = new TransferService(
                repository, new OutboxRepository(jdbc), new ObjectMapper().findAndRegisterModules());
        UUID ownerId = UUID.randomUUID();
        OffsetDateTime tiedAt = OffsetDateTime.now(ZoneOffset.UTC).minusDays(2);
        UUID firstId = UUID.fromString("00000000-0000-0000-0000-000000000001");
        UUID secondId = UUID.fromString("00000000-0000-0000-0000-000000000002");

        repository.save(historyTransfer(firstId, "pg-history-tie-1", ownerId, tiedAt));
        repository.save(historyTransfer(secondId, "pg-history-tie-2", ownerId, tiedAt));

        TransferHistoryFilter filter = new TransferHistoryFilter(null, null, Set.of());
        TransferHistoryPage<Transfer> firstPage = service.getTransferHistory(ownerId, filter, null, 1);
        assertEquals(List.of(secondId), firstPage.data().stream().map(Transfer::id).toList());
        assertNotNull(firstPage.cursorNext());

        UUID laterArrivalId = UUID.randomUUID();
        repository.save(historyTransfer(
                laterArrivalId, "pg-history-tie-late", ownerId, OffsetDateTime.now(ZoneOffset.UTC)));

        TransferHistoryPage<Transfer> secondPage =
                service.getTransferHistory(ownerId, filter, firstPage.cursorNext(), 1);
        assertEquals(List.of(firstId), secondPage.data().stream().map(Transfer::id).toList(),
                "a later-arriving, newer row must not appear in the continuation page");
        assertNull(secondPage.cursorNext());

        Integer indexCount = jdbc.queryForObject("""
                SELECT COUNT(*) FROM pg_indexes
                 WHERE schemaname = current_schema()
                   AND indexname = 'idx_transfers_owner_history'
                """, Integer.class);
        assertEquals(1, indexCount, "owner history index must be installed by Flyway");
    }

    @Test
    void historyIsOwnerScopedAndUsesStableKeysetPagination() {
        TransferRepository repository = new TransferRepository(jdbc);
        TransferService service = new TransferService(
                repository, new OutboxRepository(jdbc), new ObjectMapper().findAndRegisterModules());
        UUID ownerA = UUID.randomUUID();
        UUID ownerB = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);

        Transfer aOld = repository.save(historyTransfer(
                "pg-history-a-old", ownerA, now.minusDays(1)));
        Transfer aNew = repository.save(historyTransfer(
                "pg-history-a-new", ownerA, now.minusHours(1)));
        Transfer bNewest = repository.save(historyTransfer(
                "pg-history-b-newest", ownerB, now));

        TransferHistoryFilter filter = new TransferHistoryFilter(null, null, Set.of());
        TransferHistoryPage<Transfer> first = service.getTransferHistory(ownerA, filter, null, 1);
        assertEquals(List.of(aNew.id()), first.data().stream().map(Transfer::id).toList());
        assertNotNull(first.cursorNext());

        TransferHistoryPage<Transfer> second =
                service.getTransferHistory(ownerA, filter, first.cursorNext(), 1);
        assertEquals(List.of(aOld.id()), second.data().stream().map(Transfer::id).toList());
        assertNull(second.cursorNext());

        TransferHistoryPage<Transfer> otherOwner =
                service.getTransferHistory(ownerB, filter, null, 10);
        assertEquals(List.of(bNewest.id()), otherOwner.data().stream().map(Transfer::id).toList());

        TransferHistoryFilter byTimeAndStatus = new TransferHistoryFilter(
                now.minusHours(6), null, Set.of(TransferStatus.PENDING));
        TransferHistoryPage<Transfer> filtered =
                service.getTransferHistory(ownerA, byTimeAndStatus, null, 10);
        assertEquals(List.of(aNew.id()), filtered.data().stream().map(Transfer::id).toList());

        TransferHistoryFilter noMatchingStatus = new TransferHistoryFilter(
                null, null, Set.of(TransferStatus.RISK_CHECKING));
        assertTrue(service.getTransferHistory(ownerA, noMatchingStatus, null, 10).data().isEmpty());

        assertThrows(java.util.NoSuchElementException.class,
                () -> service.getTransfer(aNew.id(), ownerB),
                "a transfer detail lookup must also enforce the owner predicate");

        assertThrows(IllegalArgumentException.class,
                () -> service.getTransferHistory(ownerB, filter, first.cursorNext(), 1),
                "a cursor created for another owner must be rejected");
        assertTrue(first.data().stream().allMatch(t -> ownerA.equals(t.ownerId())));
        assertTrue(second.data().stream().allMatch(t -> ownerA.equals(t.ownerId())));
    }

    @Test
    void historyRemainsBoundedAndUsesOwnerIndexForTenThousandRows() {
        UUID ownerId = UUID.randomUUID();
        int inserted = jdbc.update("""
                INSERT INTO transfers (
                    id, source_account_number, dest_account_number, amount, currency,
                    status, is_internal, description, idempotency_key, correlation_id,
                    request_hash, created_at, updated_at, owner_id
                )
                SELECT md5('history-id-' || g)::uuid,
                       '001200456789', '001200987654', 1000, 'IRR',
                       'PENDING', TRUE, 'bulk history fixture',
                       'pg-history-bulk-' || g,
                       md5('history-correlation-' || g)::uuid,
                       repeat('f', 64),
                       now() - (g::text || ' seconds')::interval,
                       now() - (g::text || ' seconds')::interval,
                       ?
                  FROM generate_series(1, 10000) AS g
                """, ownerId);
        assertEquals(10_000, inserted);

        // Refresh planner statistics so EXPLAIN reflects the representative
        // history volume instead of estimating from an empty test schema.
        jdbc.execute("ANALYZE transfers");

        TransferService service = new TransferService(
                new TransferRepository(jdbc),
                new OutboxRepository(jdbc),
                new ObjectMapper().findAndRegisterModules());
        TransferHistoryPage<Transfer> page = service.getTransferHistory(
                ownerId, new TransferHistoryFilter(null, null, Set.of()), null, 50);

        assertEquals(50, page.data().size());
        assertNotNull(page.cursorNext(),
                "a bounded first page over 10,000 rows must expose a continuation cursor");

        List<String> plan = jdbc.queryForList("""
                EXPLAIN
                SELECT id
                  FROM transfers
                 WHERE owner_id = ?
                 ORDER BY created_at DESC, id DESC
                 LIMIT 51
                """, String.class, ownerId);
        String explain = String.join("\n", plan);
        assertTrue(explain.contains("idx_transfers_owner_history"),
                "history query should use the owner/time/id index; plan was:\n" + explain);
    }

    private Transfer historyTransfer(String idempotencyKey, UUID ownerId, OffsetDateTime createdAt) {
        return historyTransfer(UUID.randomUUID(), idempotencyKey, ownerId, createdAt);
    }

    private Transfer historyTransfer(UUID id, String idempotencyKey, UUID ownerId,
                                     OffsetDateTime createdAt) {
        return new Transfer(
                id,
                "001200456789",
                "001200987654",
                null,
                null,
                null,
                1000L,
                "IRR",
                TransferStatus.PENDING,
                true,
                "history integration",
                idempotencyKey,
                UUID.randomUUID(),
                "d".repeat(64),
                null,
                null,
                null,
                createdAt,
                createdAt,
                0L,
                ownerId,
                null,
                null,
                null,
                null);
    }

    @Test
    void concurrentDailyLimitChecksSerializePerSourceAccount() throws Exception {
        UUID sourceAccountId = UUID.randomUUID();
        UUID destAccountId = UUID.randomUUID();
        UUID ownerId = UUID.randomUUID();
        long dailyLimit = 50_000_000L;
        long requestAmount = 30_000_000L;
        OffsetDateTime startOfDayUtc = OffsetDateTime.now(ZoneOffset.UTC)
                .toLocalDate()
                .atStartOfDay()
                .atOffset(ZoneOffset.UTC);

        // Seed an excluded row to confirm RISK_REJECTED/FAILED/HOLD_FAILED/REVERSED
        // do not consume the account's daily limit.
        TransferRepository setupRepo = new TransferRepository(jdbc);
        setupRepo.save(new Transfer(
                UUID.randomUUID(), null, null, null, sourceAccountId, destAccountId,
                40_000_000L, "IRR", TransferStatus.RISK_REJECTED, true, "excluded rejected",
                "daily-lock-excluded-" + UUID.randomUUID(), UUID.randomUUID(), "f".repeat(64),
                "REJECT", null, null, OffsetDateTime.now(ZoneOffset.UTC),
                OffsetDateTime.now(ZoneOffset.UTC), 0L, ownerId, null, null, null, null,
                "IR120990000000000000000001", "IR330990000000000000000002"));

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<Boolean>> futures = List.of("daily-lock-1", "daily-lock-2").stream()
                    .map(key -> pool.submit(() -> {
                        DriverManagerDataSource workerDs = new DriverManagerDataSource(
                                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                        Properties props = new Properties();
                        props.setProperty("currentSchema", schema);
                        workerDs.setConnectionProperties(props);
                        TransferRepository repo = new TransferRepository(new JdbcTemplate(workerDs));
                        TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(workerDs));
                        ready.countDown();
                        assertTrue(go.await(10, TimeUnit.SECONDS));
                        return Boolean.TRUE.equals(tx.execute(status -> {
                            repo.lockDailyLimitForSourceAccount(sourceAccountId);
                            java.math.BigDecimal spent = repo.sumOutgoingAmountSince(sourceAccountId, startOfDayUtc);
                            if (spent.add(java.math.BigDecimal.valueOf(requestAmount))
                                    .compareTo(java.math.BigDecimal.valueOf(dailyLimit)) > 0) {
                                return false;
                            }
                            OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
                            repo.save(new Transfer(
                                    UUID.randomUUID(), null, null, null, sourceAccountId, destAccountId,
                                    requestAmount, "IRR", TransferStatus.PENDING, true, "concurrent daily cap",
                                    key + "-" + UUID.randomUUID(), UUID.randomUUID(), "e".repeat(64),
                                    null, null, null, now, now, 0L, ownerId, null, null, null, null,
                                    "IR120990000000000000000001", "IR330990000000000000000002"));
                            return true;
                        }));
                    }))
                    .toList();

            assertTrue(ready.await(10, TimeUnit.SECONDS));
            go.countDown();
            long accepted = 0;
            for (Future<Boolean> future : futures) {
                if (Boolean.TRUE.equals(future.get(15, TimeUnit.SECONDS))) {
                    accepted++;
                }
            }
            assertEquals(1, accepted,
                    "exactly one of two concurrent 30M requests should pass a 50M daily limit");
            assertEquals(0, java.math.BigDecimal.valueOf(requestAmount)
                    .compareTo(setupRepo.sumOutgoingAmountSince(sourceAccountId, startOfDayUtc)));
            assertEquals(1, jdbc.queryForObject(
                    "SELECT COUNT(*) FROM transfers WHERE source_account_id = ? AND status = 'PENDING'",
                    Integer.class, sourceAccountId));
        } finally {
            pool.shutdownNow();
        }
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
        long outboxBefore = count("outbox_messages");
        long sagaStepsBefore = count("saga_steps");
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
        tx.execute(status -> { publisher.publishInquireLedgerOperation(transfer); return null; });

        // S3 publishes only its five supported command types. Reversal is
        // initiated by S6 under ledger.reverse and never enters the S3 outbox.
        assertEquals(outboxBefore + 6, count("outbox_messages"));
        assertEquals(sagaStepsBefore + 5, count("saga_steps"));

        UUID secondOperationId = jdbc.queryForObject(
                "SELECT operation_id FROM saga_steps WHERE transfer_id = ? AND step = 's2-internal-transfer'",
                UUID.class, transfer.id());
        TransferRepository transferRepository = new TransferRepository(jdbc);
        UUID resultMessageId = UUID.randomUUID();
        String resultHash = "a".repeat(64);
        assertEquals(TransferRepository.S2ResultInboxRegistration.NEW,
                tx.execute(status -> transferRepository.registerS2ResultMessage(
                        resultMessageId, firstOperationId, transfer.id(), resultHash)));
        assertEquals(TransferRepository.S2ResultInboxRegistration.DUPLICATE,
                tx.execute(status -> transferRepository.registerS2ResultMessage(
                        resultMessageId, firstOperationId, transfer.id(), resultHash)));
        assertEquals(TransferRepository.S2ResultInboxRegistration.CONFLICT,
                tx.execute(status -> transferRepository.registerS2ResultMessage(
                        resultMessageId, secondOperationId, transfer.id(), resultHash)));
        assertEquals(1, count("s2_result_inbox"));

        var command = new ObjectMapper().readTree(firstPayload);
        assertEquals("3.0", command.path("schema_version").asText());
        assertEquals("HoldFunds.v3", command.path("message_type").asText());
        assertEquals(firstOperationId.toString(), command.path("operation_id").asText());
        assertEquals("001200456789", command.path("data").path("src_account_id").asText());
        assertEquals(2_500_000L, command.path("data").path("amount").asLong());
        assertEquals("IRR", command.path("data").path("currency").asText());

        var persistedByOperation = steps.findByOperationId(firstOperationId).orElseThrow();
        assertEquals(transfer.id(), persistedByOperation.transferId());
        assertEquals("s2-hold", persistedByOperation.step());

        assertTrue(steps.recordResult(transfer.id(), "s2-hold", "PENDING", "{\"outcome\":\"PENDING\"}"));
        assertTrue(steps.recordResult(transfer.id(), "s2-hold", "APPLIED", "{\"outcome\":\"APPLIED\"}"));
        assertFalse(steps.recordResult(transfer.id(), "s2-hold", "REJECTED", "{\"outcome\":\"REJECTED\"}"));
        steps.recordFailure(transfer.id(), "s2-hold", "retryable delivery failure");
        var persistedStep = steps.find(transfer.id(), "s2-hold").orElseThrow();
        assertEquals("APPLIED", persistedStep.status());
        assertEquals("{\"outcome\": \"APPLIED\"}", persistedStep.resultPayload());
        assertEquals(1, persistedStep.attempts());
        assertEquals("retryable delivery failure", persistedStep.lastError());
    }

}
