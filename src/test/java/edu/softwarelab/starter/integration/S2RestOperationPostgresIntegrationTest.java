package edu.softwarelab.starter.integration;

import static org.junit.jupiter.api.Assertions.*;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Properties;
import java.util.UUID;

import edu.softwarelab.starter.domain.S2RestOperationRepository;
import edu.softwarelab.starter.domain.Transfer;
import edu.softwarelab.starter.domain.TransferRepository;
import edu.softwarelab.starter.domain.TransferStatus;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
class S2RestOperationPostgresIntegrationTest extends TestcontainersSupport {
    private String schema;
    private DriverManagerDataSource adminDataSource;
    private JdbcTemplate jdbc;
    private S2RestOperationRepository operations;
    private UUID transferId;
    private UUID resourceId;
    private UUID correlationId;

    @BeforeEach
    void setUp() {
        schema = "s2restop_" + UUID.randomUUID().toString().replace("-", "");
        adminDataSource = new DriverManagerDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        DriverManagerDataSource dataSource = new DriverManagerDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        Properties properties = new Properties();
        properties.setProperty("currentSchema", schema);
        dataSource.setConnectionProperties(properties);
        Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema)
                .createSchemas(true).locations("classpath:db/migration").load().migrate();
        jdbc = new JdbcTemplate(dataSource);
        operations = new S2RestOperationRepository(jdbc);

        transferId = UUID.randomUUID();
        resourceId = UUID.randomUUID();
        correlationId = UUID.randomUUID();
        saveTransfer(transferId);
    }

    @AfterEach
    void tearDown() {
        if (adminDataSource != null && schema != null) {
            new JdbcTemplate(adminDataSource).execute("DROP SCHEMA IF EXISTS \"" + schema + "\" CASCADE");
        }
    }

    @Test
    void persistsExactReleaseIdentityAndRecoveryStateWithoutAllowingPayloadMutation() {
        String key = transferId + ":release";
        String body = "";
        var first = operations.prepare(transferId, correlationId, "RELEASE", key, resourceId, body);

        assertEquals("PENDING", first.status());
        assertEquals(correlationId, first.correlationId());
        assertEquals(body, first.requestBody());
        assertEquals(1, operations.findRecoverableOperations(
                OffsetDateTime.now(ZoneOffset.UTC).plusSeconds(5), 10).size());
        assertEquals(List.of(transferId), operations.findRecoverableTransferIds(
                OffsetDateTime.now(ZoneOffset.UTC).plusSeconds(5), 10));

        var retry = operations.prepare(transferId, correlationId, "RELEASE", key, resourceId, body);
        assertEquals(first.operationId(), retry.operationId());
        assertEquals(first.idempotencyKey(), retry.idempotencyKey());
        assertEquals(first.requestBody(), retry.requestBody());

        assertThrows(IllegalStateException.class,
                () -> operations.prepare(transferId, correlationId, "RELEASE", key, resourceId, "{}"));
        assertThrows(IllegalStateException.class,
                () -> operations.prepare(transferId, correlationId, "RELEASE", key, UUID.randomUUID(), body));
        assertThrows(IllegalStateException.class,
                () -> operations.prepare(transferId, UUID.randomUUID(), "RELEASE", key, resourceId, body));

        var unknown = operations.markUnknown(transferId, "RELEASE", "OUTCOME_UNKNOWN");
        assertEquals("UNKNOWN", unknown.status());
        UUID resultId = UUID.randomUUID();
        var applied = operations.markApplied(transferId, "RELEASE", resultId,
                "{\"hold_id\":\"" + resultId + "\",\"status\":\"RELEASED\"}");
        assertEquals("APPLIED", applied.status());
        assertEquals(resultId, applied.resultResourceId());
        assertTrue(operations.findRecoverableTransferIds(
                OffsetDateTime.now(ZoneOffset.UTC).plusSeconds(5), 10).isEmpty());

        assertEquals("APPLIED", operations.markRejected(transferId, "RELEASE", "409:HOLD_ALREADY_CAPTURED").status(),
                "a late rejection must not overwrite a committed response");
    }

    @Test
    void definitiveRestRejectionCodeCannotBeRewritten() {
        String key = transferId + ":release";
        operations.prepare(transferId, correlationId, "RELEASE", key, resourceId, "");
        operations.markUnknown(transferId, "RELEASE", "OUTCOME_UNKNOWN");

        var rejected = operations.markRejected(transferId, "RELEASE", "409:HOLD_ALREADY_CAPTURED");
        assertEquals("REJECTED", rejected.status());
        assertEquals("409:HOLD_ALREADY_CAPTURED", rejected.lastError());

        assertEquals(rejected,
                operations.markRejected(transferId, "RELEASE", "409:HOLD_ALREADY_CAPTURED"));
        assertThrows(IllegalStateException.class,
                () -> operations.markRejected(transferId, "RELEASE", "409:DIFFERENT_CONFLICT"));
        assertEquals("409:HOLD_ALREADY_CAPTURED",
                operations.find(transferId, "RELEASE").orElseThrow().lastError());
    }

    @Test
    void captureOperationPersistsExactIdentityAndImmutableResult() {
        UUID holdId = UUID.randomUUID();
        UUID captureEntryId = UUID.randomUUID();
        String captureKey = transferId + ":capture";
        String captureBody = "{\"transfer_type\":\"INTERNAL\",\"destination_account_id\":\"" + UUID.randomUUID() + "\"}";
        var capture = operations.prepare(transferId, correlationId, "CAPTURE", captureKey, holdId, captureBody);
        assertEquals("PENDING", capture.status());
        var appliedCapture = operations.markApplied(transferId, "CAPTURE", captureEntryId,
                "{\"entry\":{\"entry_id\":\"" + captureEntryId + "\"}}");
        assertEquals(captureEntryId, appliedCapture.resultResourceId());
        assertThrows(IllegalStateException.class,
                () -> operations.markApplied(transferId, "CAPTURE", captureEntryId,
                        "{\"entry\":{\"entry_id\":\"different-body\"}}"));

    }

    @Test
    void idempotencyKeyIsUniqueWithinAnOperationAcrossDifferentTransfers() {
        UUID otherTransfer = UUID.randomUUID();
        saveTransfer(otherTransfer);
        String key = transferId + ":capture";
        operations.prepare(transferId, correlationId, "CAPTURE", key, resourceId, "{\"transfer_type\":\"INTERNAL\"}");

        assertThrows(DataIntegrityViolationException.class,
                () -> operations.prepare(otherTransfer, correlationId, "CAPTURE", key, resourceId,
                        "{\"transfer_type\":\"EXTERNAL\"}"));
    }

    @Test
    void oneTransferCannotPersistTwoConflictingOperationsOfTheSameType() {
        operations.prepare(transferId, correlationId, "CAPTURE", transferId + ":capture", resourceId,
                "{\"transfer_type\":\"INTERNAL\"}");

        assertThrows(IllegalStateException.class,
                () -> operations.prepare(transferId, correlationId, "CAPTURE", transferId + ":capture",
                        resourceId, "{\"transfer_type\":\"EXTERNAL\"}"));
    }

    private void saveTransfer(UUID id) {
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        new TransferRepository(jdbc).save(new Transfer(
                id, "001200456789", "001200987654", null,
                UUID.randomUUID(), UUID.randomUUID(), 2_500_000L, "IRR",
                TransferStatus.RISK_APPROVED, true, "S2 REST mutation persistence integration",
                "s2-rest-op-it-" + id, UUID.randomUUID(), "c".repeat(64),
                "APPROVED", 10, null, now, now, 0L,
                UUID.randomUUID(), UUID.randomUUID(), null, null, null));
    }
}
