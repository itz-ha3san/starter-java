package edu.softwarelab.starter.integration;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Properties;
import java.util.UUID;

import com.fasterxml.jackson.databind.ObjectMapper;
import edu.softwarelab.starter.api.S4ManualRiskDecisionRequest;
import edu.softwarelab.starter.domain.Transfer;
import edu.softwarelab.starter.domain.TransferRepository;
import edu.softwarelab.starter.domain.TransferStatus;
import edu.softwarelab.starter.integration.s1.S1TransferRecheckService;
import edu.softwarelab.starter.integration.s4.S4RiskAssessmentClient;
import edu.softwarelab.starter.service.RiskAssessmentTimeoutService;
import edu.softwarelab.starter.service.S4ManualRiskDecisionService;
import edu.softwarelab.starter.service.S4ManualRiskDecisionTransactionService;
import edu.softwarelab.starter.service.S4RiskAssessmentService;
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
 * PostgreSQL-backed E2E coverage for S4 manual-review decisions and expiry.
 *
 * The S4 initial assessment and callback services are exercised against the
 * real migrated schema. The agreed S1 provider API has no customerless
 * post-review revalidation operation, so callbacks must not invoke that
 * unsupported integration; the audit event records this boundary.
 */
@Testcontainers
class SagaManualReviewE2ETest extends TestcontainersSupport {

    private String schema;
    private DriverManagerDataSource adminDataSource;
    private DriverManagerDataSource dataSource;
    private JdbcTemplate jdbc;
    private TransactionTemplate transactions;
    private ObjectMapper mapper;

    private TransferRepository transfers;
    private S4RiskAssessmentService initialAssessmentService;
    private S4ManualRiskDecisionService manualDecisionService;
    private S1TransferRecheckService s1Recheck;

    @BeforeEach
    void setUp() {
        schema = "s3review_" + UUID.randomUUID().toString().replace("-", "");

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

        initialAssessmentService = new S4RiskAssessmentService(transfers, mapper, 1);
        s1Recheck = mock(S1TransferRecheckService.class);

        S4ManualRiskDecisionTransactionService transactionService =
                new S4ManualRiskDecisionTransactionService(transfers, mapper);
        manualDecisionService = new S4ManualRiskDecisionService(
                transfers, s1Recheck, transactionService);
    }

    @AfterEach
    void tearDown() {
        if (adminDataSource != null && schema != null) {
            new JdbcTemplate(adminDataSource)
                    .execute("DROP SCHEMA IF EXISTS \"" + schema + "\" CASCADE");
        }
    }

    @Test
    void approvedManualReviewIsAppliedWithoutUnsupportedPostReviewS1Revalidation() throws Exception {
        Transfer transfer = createTransferUnderRiskAssessment();
        UUID decisionId = UUID.randomUUID();
        createManualReview(transfer.id(), decisionId);

        S4ManualRiskDecisionRequest callback = callback(
                transfer.id(), decisionId, "APPROVE");

        S4ManualRiskDecisionService.Outcome outcome = transactions.execute(status ->
                manualDecisionService.receive(
                        transfer.id(), UUID.randomUUID(), callback, transfer.correlationId().toString()));

        assertEquals(S4ManualRiskDecisionService.Outcome.APPLIED, outcome);
        assertEquals("RISK_APPROVED", status(transfer.id()));
        assertEquals(1, count("SELECT COUNT(*) FROM review_decisions WHERE transaction_id = ? AND application_status = 'APPLIED'",
                transfer.id()));
        assertEquals(1, count("SELECT COUNT(*) FROM transfer_events WHERE transfer_id = ? AND event_type = 'RISK_REVIEW_DECISION_RECEIVED'",
                transfer.id()));
        verifyNoInteractions(s1Recheck);
        String auditPayload = jdbc.queryForObject(
                "SELECT payload::text FROM transfer_events "
                        + "WHERE transfer_id = ? AND event_type = 'RISK_REVIEW_DECISION_RECEIVED'",
                String.class, transfer.id());
        assertNotNull(auditPayload);
        assertTrue(auditPayload.contains("NOT_AVAILABLE_IN_AGREED_PROVIDER_CONTRACT"));
        assertEquals("NONE", mapper.readTree(auditPayload).path("financial_action").asText());
    }

    @Test
    void rejectedManualReviewDoesNotCallS1OrStartFinancialProgression() {
        Transfer transfer = createTransferUnderRiskAssessment();
        UUID decisionId = UUID.randomUUID();
        createManualReview(transfer.id(), decisionId);

        S4ManualRiskDecisionRequest callback = callback(
                transfer.id(), decisionId, "REJECT");

        S4ManualRiskDecisionService.Outcome outcome = transactions.execute(status ->
                manualDecisionService.receive(
                        transfer.id(), UUID.randomUUID(), callback, transfer.correlationId().toString()));

        assertEquals(S4ManualRiskDecisionService.Outcome.APPLIED, outcome);
        assertEquals("RISK_REJECTED", status(transfer.id()));
        assertEquals(1, count("SELECT COUNT(*) FROM review_decisions WHERE transaction_id = ? AND application_status = 'APPLIED'",
                transfer.id()));
        assertEquals(0, count("SELECT COUNT(*) FROM outbox_messages WHERE aggregate_id = ?",
                transfer.id()));
        verifyNoInteractions(s1Recheck);
    }

    @Test
    void duplicateManualReviewDeliveryIsIdempotent() {
        Transfer transfer = createTransferUnderRiskAssessment();
        UUID decisionId = UUID.randomUUID();
        UUID deliveryId = UUID.randomUUID();
        createManualReview(transfer.id(), decisionId);

        S4ManualRiskDecisionRequest callback = callback(
                transfer.id(), decisionId, "APPROVE");

        S4ManualRiskDecisionService.Outcome first = transactions.execute(status ->
                manualDecisionService.receive(
                        transfer.id(), deliveryId, callback, transfer.correlationId().toString()));
        S4ManualRiskDecisionService.Outcome duplicate = transactions.execute(status ->
                manualDecisionService.receive(
                        transfer.id(), deliveryId, callback, transfer.correlationId().toString()));

        assertEquals(S4ManualRiskDecisionService.Outcome.APPLIED, first);
        assertEquals(S4ManualRiskDecisionService.Outcome.DUPLICATE, duplicate);
        assertEquals("RISK_APPROVED", status(transfer.id()));
        assertEquals(1, count("SELECT COUNT(*) FROM review_decisions WHERE delivery_id = ?", deliveryId));
        assertEquals(1, count("SELECT COUNT(*) FROM transfer_events WHERE transfer_id = ? AND event_type = 'RISK_REVIEW_DECISION_RECEIVED'",
                transfer.id()));
        verifyNoInteractions(s1Recheck);
    }

    @Test
    void expiredManualReviewMovesToFailedAndWritesExpiryAuditWithoutFinancialAction() {
        Transfer transfer = createTransferUnderRiskAssessment();
        UUID decisionId = UUID.randomUUID();
        createManualReview(transfer.id(), decisionId);

        OffsetDateTime deadline = jdbc.queryForObject(
                "SELECT review_deadline_at FROM transfers WHERE id = ?",
                OffsetDateTime.class, transfer.id());
        assertNotNull(deadline);
        assertEquals("RISK_MANUAL_REVIEW", status(transfer.id()));

        RiskAssessmentTimeoutService timeoutService =
                new RiskAssessmentTimeoutService(transfers, mapper, 60, 50);

        RiskAssessmentTimeoutService.SweepResult result = transactions.execute(status ->
                timeoutService.sweepAt(deadline.plusSeconds(1)));

        assertEquals(1, result.expiredManualReviews());
        assertEquals("FAILED", status(transfer.id()));
        assertEquals(1, count("SELECT COUNT(*) FROM transfer_events WHERE transfer_id = ? AND event_type = 'RISK_REVIEW_EXPIRED'",
                transfer.id()));
        assertEquals(0, count("SELECT COUNT(*) FROM outbox_messages WHERE aggregate_id = ?",
                transfer.id()));
        assertEquals(0, count("SELECT COUNT(*) FROM review_decisions WHERE transaction_id = ?",
                transfer.id()));
    }

    private Transfer createTransferUnderRiskAssessment() {
        UUID id = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);

        Transfer transfer = new Transfer(
                id,
                "001200456789",
                "001200987654",
                null,
                UUID.randomUUID(),
                UUID.randomUUID(),
                250_000L,
                "IRR",
                TransferStatus.RISK_CHECKING,
                true,
                "KAN-102 manual review E2E",
                "kan102-review-" + id,
                UUID.randomUUID(),
                sha256("KAN-102 manual review " + id),
                null,
                null,
                null,
                now,
                now,
                0L,
                UUID.randomUUID(),
                null,
                null,
                null,
                null);

        return transfers.save(transfer);
    }

    private void createManualReview(UUID transactionId, UUID decisionId) {
        S4RiskAssessmentClient.RiskAssessment assessment =
                new S4RiskAssessmentClient.RiskAssessment(
                        decisionId,
                        transactionId,
                        "REVIEW",
                        OffsetDateTime.now(ZoneOffset.UTC),
                        List.of(new S4RiskAssessmentClient.DecisionReason(
                                "MANUAL_REVIEW", "Additional human review required", null, null)));

        transactions.executeWithoutResult(status ->
                initialAssessmentService.applyInitialAssessment(assessment));

        assertEquals("RISK_MANUAL_REVIEW", status(transactionId));
    }

    private S4ManualRiskDecisionRequest callback(
            UUID transactionId, UUID decisionId, String decision) {
        return new S4ManualRiskDecisionRequest(
                decisionId,
                transactionId,
                decision,
                OffsetDateTime.now(ZoneOffset.UTC),
                List.of(new S4ManualRiskDecisionRequest.DecisionReason(
                        "MANUAL_" + decision,
                        "Human reviewer decision for E2E test",
                        null,
                        null)));
    }

    private String status(UUID transactionId) {
        return jdbc.queryForObject(
                "SELECT status FROM transfers WHERE id = ?",
                String.class, transactionId);
    }

    private int count(String sql, Object... args) {
        Integer value = jdbc.queryForObject(sql, Integer.class, args);
        return value == null ? 0 : value;
    }

    private static String sha256(String value) {
        try {
            return java.util.HexFormat.of().formatHex(
                    java.security.MessageDigest.getInstance("SHA-256")
                            .digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
