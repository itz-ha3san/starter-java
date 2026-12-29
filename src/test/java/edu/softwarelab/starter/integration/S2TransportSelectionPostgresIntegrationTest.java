package edu.softwarelab.starter.integration;

import static org.junit.jupiter.api.Assertions.*;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.UUID;

import edu.softwarelab.starter.domain.S2Transport;
import edu.softwarelab.starter.domain.S2TransportSelectionRepository;
import edu.softwarelab.starter.domain.Transfer;
import edu.softwarelab.starter.domain.TransferRepository;
import edu.softwarelab.starter.domain.TransferStatus;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
class S2TransportSelectionPostgresIntegrationTest extends TestcontainersSupport {
    private String schema;
    private DriverManagerDataSource adminDataSource;
    private DriverManagerDataSource dataSource;
    private JdbcTemplate jdbc;
    private TransferRepository transfers;
    private S2TransportSelectionRepository selections;

    @BeforeEach
    void setUp() {
        schema = "s2transport_" + UUID.randomUUID().toString().replace("-", "");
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
                .target(MigrationVersion.fromVersion("13"))
                .load()
                .migrate();

        jdbc = new JdbcTemplate(dataSource);
        transfers = new TransferRepository(jdbc);
    }

    @AfterEach
    void tearDown() {
        if (adminDataSource != null && schema != null) {
            new JdbcTemplate(adminDataSource)
                    .execute("DROP SCHEMA IF EXISTS \"" + schema + "\" CASCADE");
        }
    }

    @Test
    void migrationPinsLegacyTransfersToKafkaAndSelectionCannotSwitchAfterFirstWrite() {
        UUID legacyTransferId = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        jdbc.update("""
                INSERT INTO transfers (
                    id, source_account_number, dest_account_number, dest_iban,
                    source_account_id, dest_account_id, amount, currency, status,
                    is_internal, description, idempotency_key, correlation_id,
                    risk_decision, risk_score, external_reference, request_hash, created_at, updated_at,
                    owner_id, risk_decision_id, review_reason, review_deadline_at, failure_reason
                ) VALUES (?, ?, ?, NULL, ?, ?, ?, 'IRR', ?, TRUE, ?, ?, ?, 'APPROVED', 10, NULL, ?, ?, ?, ?, ?, NULL, NULL, NULL)
                """,
                legacyTransferId, "001200456789", "001200987654",
                UUID.randomUUID(), UUID.randomUUID(), 2_500_000L, TransferStatus.RISK_APPROVED.name(),
                "KAN-110 transport selection integration", "s2-transport-it-" + legacyTransferId,
                UUID.randomUUID(), "d".repeat(64), now, now,
                UUID.randomUUID(), UUID.randomUUID());

        // Apply only the new transport-pin migration after the legacy transfer exists.
        Flyway.configure()
                .dataSource(dataSource)
                .schemas(schema)
                .defaultSchema(schema)
                .createSchemas(true)
                .locations("classpath:db/migration")
                .load()
                .migrate();

        selections = new S2TransportSelectionRepository(jdbc);
        assertEquals(S2Transport.KAFKA, selections.findOrDefaultKafka(legacyTransferId));
        assertEquals(S2Transport.KAFKA,
                selections.selectOrGet(legacyTransferId, S2Transport.REST),
                "existing in-flight transfers must remain on Kafka after deployment");

        UUID newTransferId = UUID.randomUUID();
        saveTransfer(newTransferId, TransferStatus.RISK_APPROVED);
        assertEquals(S2Transport.KAFKA, selections.findOrDefaultKafka(newTransferId),
                "an unselected transfer defaults safely to Kafka");

        assertEquals(S2Transport.REST, selections.selectOrGet(newTransferId, S2Transport.REST));
        assertEquals(S2Transport.REST, selections.selectOrGet(newTransferId, S2Transport.KAFKA),
                "a later config change must not change this transfer's pinned transport");

        assertEquals(List.of(newTransferId), selections.findRestRecoveryCandidates(50));
    }

    @Test
    void recoveryIncludesClearingOnlyAfterAnImmutableS5FinalDecisionExists() {
        Flyway.configure()
                .dataSource(dataSource)
                .schemas(schema)
                .defaultSchema(schema)
                .createSchemas(true)
                .locations("classpath:db/migration")
                .load()
                .migrate();
        jdbc = new JdbcTemplate(dataSource);
        transfers = new TransferRepository(jdbc);
        selections = new S2TransportSelectionRepository(jdbc);

        UUID transferId = UUID.randomUUID();
        saveTransfer(transferId, TransferStatus.CLEARING);
        assertEquals(S2Transport.REST, selections.selectOrGet(transferId, S2Transport.REST));
        assertTrue(selections.findRestRecoveryCandidates(50).isEmpty(),
                "CLEARING without an authoritative final decision must not dispatch Capture or Release");

        jdbc.update("""
                INSERT INTO s5_final_decisions (transfer_id, decision, event_id, payload_hash)
                VALUES (?, 'FAILED', ?, ?)
                """, transferId, UUID.randomUUID(), "a".repeat(64));

        assertEquals("FAILED", selections.findS5FinalDecision(transferId).orElseThrow());
        assertEquals(List.of(transferId), selections.findRestRecoveryCandidates(50));
    }

    @Test
    void recoveryBatchDoesNotStarveTransfersAfterOlderCandidatesWereRetried() {
        Flyway.configure()
                .dataSource(dataSource)
                .schemas(schema)
                .defaultSchema(schema)
                .createSchemas(true)
                .locations("classpath:db/migration")
                .load()
                .migrate();
        jdbc = new JdbcTemplate(dataSource);
        transfers = new TransferRepository(jdbc);
        selections = new S2TransportSelectionRepository(jdbc);

        List<UUID> retried = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            UUID transferId = UUID.randomUUID();
            saveTransfer(transferId, TransferStatus.HOLDING);
            selections.selectOrGet(transferId, S2Transport.REST);
            retried.add(transferId);
        }

        UUID notYetRetried = UUID.randomUUID();
        saveTransfer(notYetRetried, TransferStatus.HOLDING);
        selections.selectOrGet(notYetRetried, S2Transport.REST);

        // Simulate a fresh failed recovery attempt for the first full batch.
        OffsetDateTime retryObservedAt = OffsetDateTime.now(ZoneOffset.UTC).plusSeconds(5);
        for (UUID transferId : retried) {
            jdbc.update("""
                    INSERT INTO transfer_events (id, transfer_id, event_type, payload, occurred_at)
                    VALUES (?, ?, 'S2_RESULT_UNKNOWN', '{}'::jsonb, ?)
                    """, UUID.randomUUID(), transferId, retryObservedAt);
        }

        assertEquals(List.of(notYetRetried), selections.findRestRecoveryCandidates(1),
                "recently retried unresolved rows must move behind untouched candidates");
    }

    private void saveTransfer(UUID id, TransferStatus status) {
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        transfers.save(new Transfer(
                id, "001200456789", "001200987654", null,
                UUID.randomUUID(), UUID.randomUUID(), 2_500_000L, "IRR",
                status, true, "KAN-110 transport selection integration",
                "s2-transport-it-" + id, UUID.randomUUID(), "d".repeat(64),
                "APPROVED", 10, null, now, now, 0L,
                UUID.randomUUID(), UUID.randomUUID(), null, null, null));
    }
}
