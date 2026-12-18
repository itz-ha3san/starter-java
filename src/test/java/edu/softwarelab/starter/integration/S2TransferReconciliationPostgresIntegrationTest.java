package edu.softwarelab.starter.integration;

import static org.junit.jupiter.api.Assertions.*;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Properties;
import java.util.UUID;

import edu.softwarelab.starter.domain.S2TransferReconciliationRepository;
import edu.softwarelab.starter.domain.Transfer;
import edu.softwarelab.starter.domain.TransferRepository;
import edu.softwarelab.starter.domain.TransferStatus;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
class S2TransferReconciliationPostgresIntegrationTest extends TestcontainersSupport {
    private String schema;
    private DriverManagerDataSource adminDataSource;
    private JdbcTemplate jdbc;
    private TransferRepository transfers;
    private S2TransferReconciliationRepository queue;
    private UUID transferId;
    private UUID correlationId;

    @BeforeEach
    void setUp() {
        schema = "s2recon_" + UUID.randomUUID().toString().replace("-", "");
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
        transfers = new TransferRepository(jdbc);
        queue = new S2TransferReconciliationRepository(jdbc);
        transferId = UUID.randomUUID();
        correlationId = UUID.randomUUID();
        saveTransfer();
    }

    @AfterEach
    void tearDown() {
        if (adminDataSource != null && schema != null) {
            new JdbcTemplate(adminDataSource).execute("DROP SCHEMA IF EXISTS \"" + schema + "\" CASCADE");
        }
    }

    @Test
    void onlySettledTransferCanMoveToReversedWithExpectedVersion() {
        Transfer t = transfers.findById(transferId).orElseThrow();
        assertTrue(transfers.updateStatus(transferId, TransferStatus.HOLDING, t.version()));
        t = transfers.findById(transferId).orElseThrow();
        assertTrue(transfers.updateStatus(transferId, TransferStatus.EXECUTING, t.version()));
        t = transfers.findById(transferId).orElseThrow();
        assertTrue(transfers.updateStatus(transferId, TransferStatus.SETTLED, t.version()));

        Transfer settled = transfers.findById(transferId).orElseThrow();
        assertTrue(transfers.markReversedFromS2Inquiry(transferId, settled.version()));

        Transfer reversed = transfers.findById(transferId).orElseThrow();
        assertEquals(TransferStatus.REVERSED, reversed.status());
        assertTrue(reversed.version() > settled.version());
        assertFalse(transfers.markReversedFromS2Inquiry(transferId, settled.version()));
        assertFalse(transfers.markReversedFromS2Inquiry(transferId, reversed.version()));
    }

    @Test
    void settledTransitionAtomicallyQueuesOneReadOnlyReconciliation() {
        Transfer t = transfers.findById(transferId).orElseThrow();
        assertTrue(transfers.updateStatus(transferId, TransferStatus.HOLDING, t.version()));
        t = transfers.findById(transferId).orElseThrow();
        assertTrue(transfers.updateStatus(transferId, TransferStatus.EXECUTING, t.version()));
        t = transfers.findById(transferId).orElseThrow();
        assertTrue(transfers.updateStatus(transferId, TransferStatus.SETTLED, t.version()));

        List<S2TransferReconciliationRepository.Claim> first = queue.claimDue(10, 60);
        assertEquals(1, first.size());
        assertEquals(transferId, first.get(0).transferId());

        assertTrue(queue.recordObservation(first.get(0), "CAPTURED", 300_000));
        assertTrue(queue.claimDue(10, 60).isEmpty(), "CAPTURED remains queued but is not immediately due");
    }

    @Test
    void leaseExpiresAndAnotherInstanceCanRecoverWorkAfterProcessFailure() {
        Transfer t = transfers.findById(transferId).orElseThrow();
        transfers.updateStatus(transferId, TransferStatus.HOLDING, t.version());
        t = transfers.findById(transferId).orElseThrow();
        transfers.updateStatus(transferId, TransferStatus.EXECUTING, t.version());
        t = transfers.findById(transferId).orElseThrow();
        transfers.updateStatus(transferId, TransferStatus.SETTLED, t.version());

        List<S2TransferReconciliationRepository.Claim> first = queue.claimDue(1, 10);
        assertEquals(1, first.size());
        assertTrue(queue.claimDue(1, 10).isEmpty());
        jdbc.update("""
                UPDATE s2_transfer_reconciliation_queue
                   SET lease_until = now() - INTERVAL '1 second'
                 WHERE transfer_id = ?
                """, transferId);
        List<S2TransferReconciliationRepository.Claim> second = queue.claimDue(1, 10);
        assertEquals(1, second.size());
        assertNotEquals(first.get(0).leaseToken(), second.get(0).leaseToken());
    }

    @Test
    void expiredLeaseCannotOverwriteTheNewClaim() {
        Transfer t = transfers.findById(transferId).orElseThrow();
        transfers.updateStatus(transferId, TransferStatus.HOLDING, t.version());
        t = transfers.findById(transferId).orElseThrow();
        transfers.updateStatus(transferId, TransferStatus.EXECUTING, t.version());
        t = transfers.findById(transferId).orElseThrow();
        transfers.updateStatus(transferId, TransferStatus.SETTLED, t.version());

        var first = queue.claimDue(1, 10).get(0);
        jdbc.update("""
                UPDATE s2_transfer_reconciliation_queue
                   SET lease_until = now() - INTERVAL '1 second'
                 WHERE transfer_id = ?
                """, transferId);
        var second = queue.claimDue(1, 10).get(0);
        assertFalse(queue.recordObservation(first, "CAPTURED", 300_000));
        assertTrue(queue.recordObservation(second, "CAPTURED", 300_000));
    }

    private void saveTransfer() {
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        transfers.save(new Transfer(transferId, "001200456789", "001200987654", null,
                UUID.randomUUID(), UUID.randomUUID(), 2_500_000L, "IRR",
                TransferStatus.RISK_APPROVED, true, "S2 reversal reconciliation integration",
                "s2-recon-it-" + transferId, correlationId, "c".repeat(64),
                "APPROVED", 10, null, now, now, 0L, UUID.randomUUID(), UUID.randomUUID(),
                null, null, null));
    }
}
