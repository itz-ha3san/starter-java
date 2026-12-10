package edu.softwarelab.starter.integration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import com.fasterxml.jackson.databind.ObjectMapper;
import edu.softwarelab.starter.domain.OutboxRepository;
import edu.softwarelab.starter.domain.SagaDriverRepository;
import edu.softwarelab.starter.domain.SagaStepRepository;
import edu.softwarelab.starter.domain.Transfer;
import edu.softwarelab.starter.domain.TransferRepository;
import edu.softwarelab.starter.domain.TransferStatus;
import edu.softwarelab.starter.service.S2CommandPublisher;
import edu.softwarelab.starter.service.SagaCommandService;
import edu.softwarelab.starter.service.SagaDriver;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * PostgreSQL integration coverage for concurrent row claiming and durable
 * Driver recovery after a process/instance restart.
 * <p>
 * Uses the shared GHCR-backed Testcontainers infrastructure.
 */
@Testcontainers
class SagaDriverPostgresIntegrationTest extends TestcontainersSupport {

    private String schema;
    private DriverManagerDataSource adminDataSource;
    private DriverManagerDataSource dataSource;
    private JdbcTemplate jdbc;
    private TransactionTemplate transactions;
    private SagaDriverRepository candidates;
    private SagaStepRepository steps;
    private OutboxRepository outbox;
    private Transfer seededTransfer;

    @BeforeEach
    void setUp() {
        schema = "s3driver_" + UUID.randomUUID().toString().replace("-", "");

        adminDataSource = new DriverManagerDataSource(
                POSTGRES.getJdbcUrl(),
                POSTGRES.getUsername(),
                POSTGRES.getPassword());

        dataSource = new DriverManagerDataSource(
                POSTGRES.getJdbcUrl(),
                POSTGRES.getUsername(),
                POSTGRES.getPassword());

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
        transactions = new TransactionTemplate(
                new DataSourceTransactionManager(dataSource));

        candidates = new SagaDriverRepository(jdbc);
        steps = new SagaStepRepository(jdbc);
        outbox = new OutboxRepository(jdbc);

        seededTransfer = holdingTransfer();
        new TransferRepository(jdbc).save(seededTransfer);
    }

    @AfterEach
    void tearDown() {
        if (adminDataSource != null && schema != null) {
            new JdbcTemplate(adminDataSource)
                    .execute("DROP SCHEMA IF EXISTS \"" + schema + "\" CASCADE");
        }
    }

    @Test
    void concurrentDriversNeverClaimTheSameLockedTransfer() throws Exception {
        ExecutorService workers = Executors.newFixedThreadPool(2);
        CountDownLatch firstDriverLockedRow = new CountDownLatch(1);
        CountDownLatch allowFirstDriverToCommit = new CountDownLatch(1);

        try {
            Future<Integer> first = workers.submit(() ->
                    transactions.execute(status -> {
                        List<Transfer> claimed =
                                candidates.claimByStatus(TransferStatus.HOLDING, 10);

                        assertEquals(1, claimed.size());
                        firstDriverLockedRow.countDown();

                        try {
                            assertTrue(allowFirstDriverToCommit.await(
                                    5, TimeUnit.SECONDS));
                        } catch (InterruptedException ex) {
                            Thread.currentThread().interrupt();
                            throw new IllegalStateException(ex);
                        }

                        return claimed.size();
                    }));

            assertTrue(firstDriverLockedRow.await(5, TimeUnit.SECONDS));

            Future<Integer> second = workers.submit(() ->
                    transactions.execute(status ->
                            candidates.claimByStatus(
                                    TransferStatus.HOLDING, 10).size()));

            assertEquals(
                    0,
                    second.get(5, TimeUnit.SECONDS),
                    "FOR UPDATE SKIP LOCKED must make the second Driver skip the first Driver's row");

            allowFirstDriverToCommit.countDown();

            assertEquals(1, first.get(5, TimeUnit.SECONDS));

            Integer claimableAfterCommit = transactions.execute(status ->
                    candidates.claimByStatus(TransferStatus.HOLDING, 10).size());

            assertEquals(
                    1,
                    claimableAfterCommit.intValue(),
                    "the row becomes claimable again after the first transaction commits");

        } finally {
            allowFirstDriverToCommit.countDown();
            workers.shutdownNow();
            assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void restartedDriverReusesPersistedSagaStepAndOutboxCommandWithoutDuplicate()
            throws Exception {

        ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();

        S2CommandPublisher publisher =
                new S2CommandPublisher(steps, outbox, mapper);

        SagaCommandService sagaCommands =
                new SagaCommandService(outbox, steps, mapper);

        SagaDriver firstInstance =
                new SagaDriver(candidates, steps, publisher, sagaCommands);

        firstInstance.drive();

        UUID expectedMessageId = UUID.nameUUIDFromBytes(
                ("labbank-saga-message:s2-hold:" + seededTransfer.id())
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));

        Integer firstOutboxCount = jdbc.queryForObject(
                "SELECT COUNT(*) FROM outbox_messages WHERE id = ?",
                Integer.class,
                expectedMessageId);
        UUID firstOperationId = jdbc.queryForObject(
                "SELECT operation_id FROM saga_steps WHERE transfer_id = ? AND step = 's2-hold'",
                UUID.class,
                seededTransfer.id());

        assertEquals(1, firstOutboxCount.intValue());
        assertEquals("HOLDING", jdbc.queryForObject(
                "SELECT status FROM transfers WHERE id = ?", String.class, seededTransfer.id()));
        assertEquals("PENDING", jdbc.queryForObject(
                "SELECT status FROM saga_steps WHERE transfer_id = ? AND step = 's2-hold'",
                String.class, seededTransfer.id()));

        String firstPayload = jdbc.queryForObject(
                """
                SELECT command_payload::text
                  FROM saga_steps
                 WHERE transfer_id = ?
                   AND step = 's2-hold'
                """,
                String.class,
                seededTransfer.id());

        assertNotNull(firstPayload);

        // A new Driver instance models process restart.
        // It must reuse the persisted command without creating another one.
        SagaDriver restartedInstance =
                new SagaDriver(candidates, steps, publisher, sagaCommands);

        restartedInstance.drive();

        Integer secondOutboxCount = jdbc.queryForObject(
                "SELECT COUNT(*) FROM outbox_messages WHERE id = ?",
                Integer.class,
                expectedMessageId);

        String secondPayload = jdbc.queryForObject(
                """
                SELECT command_payload::text
                  FROM saga_steps
                 WHERE transfer_id = ?
                   AND step = 's2-hold'
                """,
                String.class,
                seededTransfer.id());

        assertEquals(
                1,
                secondOutboxCount.intValue(),
                "restarting the Driver must not enqueue a second financial command");

        UUID secondOperationId = jdbc.queryForObject(
                "SELECT operation_id FROM saga_steps WHERE transfer_id = ? AND step = 's2-hold'",
                UUID.class,
                seededTransfer.id());

        assertEquals(
                firstPayload,
                secondPayload,
                "the persisted canonical command body must remain unchanged across restart");
        assertEquals(firstOperationId, secondOperationId,
                "a restarted Driver must keep the original logical operation identity");
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM saga_steps WHERE transfer_id = ? AND step = 's2-hold'",
                Integer.class, seededTransfer.id()),
                "restart must reuse the existing Saga step");
        assertEquals("HOLDING", jdbc.queryForObject(
                "SELECT status FROM transfers WHERE id = ?", String.class, seededTransfer.id()),
                "a persisted Hold command is not proof that S2 applied it");
    }


    @Test
    void concurrentLateUnknownCannotOverwriteAnAlreadyCommittedDefinitiveResult()
            throws Exception {
        steps.ensureStep(seededTransfer.id(), "s2-hold");
        ExecutorService workers = Executors.newFixedThreadPool(2);
        CountDownLatch definitiveRecorded = new CountDownLatch(1);
        CountDownLatch allowDefinitiveCommit = new CountDownLatch(1);
        CountDownLatch unknownAttemptStarted = new CountDownLatch(1);

        try {
            Future<Boolean> definitive = workers.submit(() ->
                    transactions.execute(status -> {
                        boolean recorded = steps.recordResult(
                                seededTransfer.id(), "s2-hold", "APPLIED",
                                "{\"outcome\":\"APPLIED\"}");
                        assertTrue(recorded);
                        definitiveRecorded.countDown();
                        await(allowDefinitiveCommit);
                        return recorded;
                    }));

            assertTrue(definitiveRecorded.await(5, TimeUnit.SECONDS));
            Future<Boolean> lateUnknown = workers.submit(() ->
                    transactions.execute(status -> {
                        unknownAttemptStarted.countDown();
                        return steps.recordResult(seededTransfer.id(), "s2-hold", "UNKNOWN",
                                "{\"outcome\":\"UNKNOWN\"}");
                    }));

            assertTrue(unknownAttemptStarted.await(5, TimeUnit.SECONDS));
            allowDefinitiveCommit.countDown();

            assertTrue(definitive.get(5, TimeUnit.SECONDS));
            assertEquals(false, lateUnknown.get(5, TimeUnit.SECONDS));
            assertEquals("APPLIED", jdbc.queryForObject(
                    "SELECT status FROM saga_steps WHERE transfer_id = ? AND step = 's2-hold'",
                    String.class, seededTransfer.id()));
            assertEquals("APPLIED", jdbc.queryForObject(
                    "SELECT result_payload->>'outcome' FROM saga_steps WHERE transfer_id = ? AND step = 's2-hold'",
                    String.class, seededTransfer.id()));
        } finally {
            allowDefinitiveCommit.countDown();
            workers.shutdownNow();
            assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void concurrentDefinitiveResultSupersedesAnEarlierUnknownResult()
            throws Exception {
        steps.ensureStep(seededTransfer.id(), "s2-hold");
        ExecutorService workers = Executors.newFixedThreadPool(2);
        CountDownLatch unknownRecorded = new CountDownLatch(1);
        CountDownLatch allowUnknownCommit = new CountDownLatch(1);
        CountDownLatch definitiveAttemptStarted = new CountDownLatch(1);

        try {
            Future<Boolean> unknown = workers.submit(() ->
                    transactions.execute(status -> {
                        boolean recorded = steps.recordResult(
                                seededTransfer.id(), "s2-hold", "UNKNOWN",
                                "{\"outcome\":\"UNKNOWN\"}");
                        assertTrue(recorded);
                        unknownRecorded.countDown();
                        await(allowUnknownCommit);
                        return recorded;
                    }));

            assertTrue(unknownRecorded.await(5, TimeUnit.SECONDS));
            Future<Boolean> definitive = workers.submit(() ->
                    transactions.execute(status -> {
                        definitiveAttemptStarted.countDown();
                        return steps.recordResult(seededTransfer.id(), "s2-hold", "APPLIED",
                                "{\"outcome\":\"APPLIED\"}");
                    }));

            assertTrue(definitiveAttemptStarted.await(5, TimeUnit.SECONDS));
            allowUnknownCommit.countDown();

            assertTrue(unknown.get(5, TimeUnit.SECONDS));
            assertTrue(definitive.get(5, TimeUnit.SECONDS));
            assertEquals("APPLIED", jdbc.queryForObject(
                    "SELECT status FROM saga_steps WHERE transfer_id = ? AND step = 's2-hold'",
                    String.class, seededTransfer.id()));
            assertEquals("APPLIED", jdbc.queryForObject(
                    "SELECT result_payload->>'outcome' FROM saga_steps WHERE transfer_id = ? AND step = 's2-hold'",
                    String.class, seededTransfer.id()));
        } finally {
            allowUnknownCommit.countDown();
            workers.shutdownNow();
            assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Timed out waiting to release concurrent result transaction");
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(ex);
        }
    }

    private static Transfer holdingTransfer() {
        UUID id = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);

        return new Transfer(
                id,
                "001200456789",
                "001200987654",
                null,
                UUID.randomUUID(),
                UUID.randomUUID(),
                250000L,
                "IRR",
                TransferStatus.HOLDING,
                true,
                "KAN-102 concurrent and restart test",
                "kan102-lock-" + id,
                UUID.randomUUID(),
                sha256("KAN-102 concurrent and restart test"),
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

    private static String sha256(String value) {
        try {
            byte[] digest = java.security.MessageDigest
                    .getInstance("SHA-256")
                    .digest(value.getBytes(
                            java.nio.charset.StandardCharsets.UTF_8));

            return java.util.HexFormat.of().formatHex(digest);

        } catch (java.security.NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
