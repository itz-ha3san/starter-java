package edu.softwarelab.starter.integration;

import static org.junit.jupiter.api.Assertions.*;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Properties;
import java.util.List;
import java.util.UUID;

import edu.softwarelab.starter.domain.S2HoldOperationRepository;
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
class S2HoldOperationPostgresIntegrationTest extends TestcontainersSupport {
    private String schema;
    private DriverManagerDataSource adminDataSource;
    private JdbcTemplate jdbc;
    private S2HoldOperationRepository operations;
    private UUID transferId;

    @BeforeEach
    void setUp() {
        schema = "s2hold_" + UUID.randomUUID().toString().replace("-", "");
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
        operations = new S2HoldOperationRepository(jdbc);

        transferId = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        new TransferRepository(jdbc).save(new Transfer(
                transferId, "001200456789", "001200987654", null,
                UUID.randomUUID(), UUID.randomUUID(), 2_500_000L, "IRR",
                TransferStatus.RISK_APPROVED, true, "KAN-31 persistence integration",
                "s2-hold-it-" + transferId, UUID.randomUUID(), "a".repeat(64),
                "APPROVED", 10, null, now, now, 0L,
                UUID.randomUUID(), UUID.randomUUID(), null, null, null));
    }

    @AfterEach
    void tearDown() {
        if (adminDataSource != null && schema != null) {
            new JdbcTemplate(adminDataSource)
                    .execute("DROP SCHEMA IF EXISTS \"" + schema + "\" CASCADE");
        }
    }

    @Test
    void storesExactRequestAndReusesItAcrossUnknownRecoveryAndAppliedResult() {
        String key = transferId + ":hold";
        String body = "{\"transfer_id\":\"" + transferId + "\",\"amount\":2500000}";

        var first = operations.prepare(transferId, key, body);
        assertTrue(operations.existsByTransferId(transferId));
        assertEquals(List.of(transferId), operations.findRecoverableTransferIds(
                OffsetDateTime.now(ZoneOffset.UTC).plusSeconds(5), 10));
        assertEquals("PENDING", first.status());
        assertEquals(body, first.requestBody());

        var retry = operations.prepare(transferId, key, body);
        assertEquals(first.idempotencyKey(), retry.idempotencyKey());
        assertEquals(first.requestBody(), retry.requestBody());

        var unknown = operations.markUnknown(transferId, "OUTCOME_UNKNOWN");
        assertEquals("UNKNOWN", unknown.status());
        assertEquals(body, unknown.requestBody());

        UUID holdId = UUID.randomUUID();
        var applied = operations.markApplied(transferId, holdId, "{\"hold_id\":\"" + holdId + "\"}");
        assertEquals("APPLIED", applied.status());
        assertEquals(holdId, applied.holdId());
        assertNotNull(applied.responseBody());
        assertTrue(operations.findRecoverableTransferIds(
                OffsetDateTime.now(ZoneOffset.UTC).plusSeconds(5), 10).isEmpty());

        String immutableResponse = applied.responseBody();
        assertEquals(applied, operations.markApplied(transferId, holdId, immutableResponse),
                "an identical duplicate receipt must be idempotent");
        assertThrows(IllegalStateException.class,
                () -> operations.markApplied(transferId, holdId, "{\\"hold_id\\":\\"" + holdId
                        + "\\",\\"status\\":\\"DIFFERENT\\"}"));
        assertThrows(IllegalStateException.class,
                () -> operations.markApplied(transferId, UUID.randomUUID(), immutableResponse));
        assertEquals(immutableResponse, operations.findByTransferId(transferId).orElseThrow().responseBody(),
                "a committed Hold response must never be overwritten by a later response");

        assertThrows(IllegalStateException.class,
                () -> operations.prepare(transferId, key, body + " "));
        assertEquals("APPLIED", operations.markRejected(
                transferId, "INSUFFICIENT_FUNDS").status(),
                "a late rejection must not overwrite an already confirmed Hold");
    }

    @Test
    void definitiveHoldRejectionCodeCannotBeRewritten() {
        String key = transferId + ":hold";
        String body = "{\\"transfer_id\\":\\"" + transferId + "\\"}";
        operations.prepare(transferId, key, body);

        var rejected = operations.markRejected(transferId, "INSUFFICIENT_FUNDS");
        assertEquals("REJECTED", rejected.status());
        assertEquals("INSUFFICIENT_FUNDS", rejected.lastError());

        assertEquals(rejected, operations.markRejected(transferId, "INSUFFICIENT_FUNDS"));
        assertThrows(IllegalStateException.class,
                () -> operations.markRejected(transferId, "ACCOUNT_BLOCKED"));
        assertEquals("INSUFFICIENT_FUNDS",
                operations.findByTransferId(transferId).orElseThrow().lastError());
    }

    @Test
    void rejectsChangingTheStableIdempotencyKeyOrBodyForAnExistingTransfer() {
        String body = "{\"transfer_id\":\"" + transferId + "\"}";
        operations.prepare(transferId, transferId + ":hold", body);

        assertThrows(IllegalStateException.class,
                () -> operations.prepare(transferId, transferId + ":different", body));
        assertThrows(IllegalStateException.class,
                () -> operations.prepare(transferId, transferId + ":hold", body + " "));
    }

    @Test
    void enforcesIdempotencyKeyUniquenessAcrossDifferentTransfers() {
        UUID otherTransferId = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        new TransferRepository(jdbc).save(new Transfer(
                otherTransferId, "001200456789", "001200987654", null,
                UUID.randomUUID(), UUID.randomUUID(), 1_000L, "IRR",
                TransferStatus.RISK_APPROVED, true, "KAN-31 second transfer",
                "s2-hold-it-" + otherTransferId, UUID.randomUUID(), "b".repeat(64),
                "APPROVED", 10, null, now, now, 0L,
                UUID.randomUUID(), UUID.randomUUID(), null, null, null));

        String key = transferId + ":hold";
        operations.prepare(transferId, key, "{\"transfer_id\":\"" + transferId + "\"}");
        assertThrows(DataIntegrityViolationException.class,
                () -> operations.prepare(otherTransferId, key,
                        "{\"transfer_id\":\"" + otherTransferId + "\"}"));
    }
}
