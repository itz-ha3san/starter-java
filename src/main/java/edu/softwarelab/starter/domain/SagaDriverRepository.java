package edu.softwarelab.starter.domain;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * Claims active transfers for the state-driven SagaDriver.
 * The caller must keep the surrounding transaction open while it creates the
 * corresponding outbox command; PostgreSQL then holds each row lock until the
 * transfer update/outbox insert commits or rolls back.
 */
@Repository
public class SagaDriverRepository {

    private static final String SELECT_COLUMNS = """
            SELECT id, source_account_number, dest_account_number, dest_iban,
                   source_account_id, dest_account_id, amount, currency, status,
                   is_internal, description, idempotency_key, correlation_id,
                   risk_decision, risk_score, external_reference,
                   request_hash, created_at, updated_at, version,
                   owner_id, risk_decision_id, review_reason, review_deadline_at, failure_reason,
                   source_sheba, destination_sheba
              FROM transfers
            """;

    private final JdbcTemplate jdbc;

    public SagaDriverRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Claims one bounded batch for a single state. Multiple application
     * instances skip rows already locked by another Driver instance.
     */
    public List<Transfer> claimByStatus(TransferStatus status, int limit) {
        if (status == null) throw new IllegalArgumentException("transfer status is required");
        int boundedLimit = Math.max(1, Math.min(limit, 200));
        return jdbc.query(SELECT_COLUMNS + """
                 WHERE status = ?
                 ORDER BY created_at ASC, id ASC
                 LIMIT ?
                 FOR UPDATE SKIP LOCKED
                """, SagaDriverRepository::mapTransfer, status.name(), boundedLimit);
    }

    /** Used for the legacy EXECUTING -> S5 recovery path, whose command is not a saga_steps row. */
    public boolean outboxMessageExists(UUID messageId) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM outbox_messages WHERE id = ?", Integer.class, messageId);
        return count != null && count > 0;
    }

    private static Transfer mapTransfer(ResultSet rs, int rowNum) throws SQLException {
        return new Transfer(
                rs.getObject("id", UUID.class),
                rs.getString("source_account_number"),
                rs.getString("dest_account_number"),
                rs.getString("dest_iban"),
                rs.getObject("source_account_id", UUID.class),
                rs.getObject("dest_account_id", UUID.class),
                rs.getLong("amount"),
                rs.getString("currency"),
                TransferStatus.valueOf(rs.getString("status")),
                rs.getBoolean("is_internal"),
                rs.getString("description"),
                rs.getString("idempotency_key"),
                rs.getObject("correlation_id", UUID.class),
                rs.getString("request_hash"),
                rs.getString("risk_decision"),
                rs.getObject("risk_score", Integer.class),
                rs.getString("external_reference"),
                toOffsetDateTime(rs, "created_at"),
                toOffsetDateTime(rs, "updated_at"),
                rs.getLong("version"),
                rs.getObject("owner_id", UUID.class),
                rs.getObject("risk_decision_id", UUID.class),
                rs.getString("review_reason"),
                toOffsetDateTime(rs, "review_deadline_at"),
                rs.getString("failure_reason"),
                rs.getString("source_sheba"),
                rs.getString("destination_sheba"));
    }

    private static OffsetDateTime toOffsetDateTime(ResultSet rs, String column) throws SQLException {
        Object value = rs.getObject(column);
        if (value == null) return null;
        if (value instanceof OffsetDateTime dateTime) return dateTime;
        if (value instanceof Timestamp timestamp) return timestamp.toInstant().atOffset(ZoneOffset.UTC);
        return rs.getTimestamp(column).toInstant().atOffset(ZoneOffset.UTC);
    }
}
