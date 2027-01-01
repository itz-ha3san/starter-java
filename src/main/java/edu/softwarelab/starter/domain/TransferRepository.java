package edu.softwarelab.starter.domain;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/**
 * JDBC-based repository for {@link Transfer} and {@link TransferEvent}.
 *
 * <p>Uses {@link JdbcTemplate} directly (no JPA/Hibernate). Snake-case columns
 * are mapped manually because the domain records use camelCase field names.
 * UUIDs are stored natively (PostgreSQL {@code uuid}); timestamps are stored as
 * {@code TIMESTAMPTZ} and read back as {@link java.time.OffsetDateTime}.
 *
 * <p>The {@code save} method uses the database-enforced unique idempotency key
 * and {@code INSERT ... ON CONFLICT (idempotency_key) DO NOTHING}. Concurrent
 * requests therefore converge on the same canonical transfer row.
 */
@Repository
public class TransferRepository {

    private static final Logger log = LoggerFactory.getLogger(TransferRepository.class);

    private static final String SQL_FIND_BY_ID =
            """
            SELECT id, source_account_number, dest_account_number, dest_iban,
                   source_account_id, dest_account_id, amount, currency, status,
                   is_internal, description, idempotency_key, correlation_id,
                   risk_decision, risk_score, external_reference,
                   request_hash, created_at, updated_at, version,
                   owner_id, risk_decision_id, review_reason, review_deadline_at, failure_reason,
                   source_sheba, destination_sheba
              FROM transfers
             WHERE id = ?
            """;

    private static final String SQL_FIND_BY_IDEMPOTENCY_KEY =
            """
            SELECT id, source_account_number, dest_account_number, dest_iban,
                   source_account_id, dest_account_id, amount, currency, status,
                   is_internal, description, idempotency_key, correlation_id,
                   risk_decision, risk_score, external_reference,
                   request_hash, created_at, updated_at, version,
                   owner_id, risk_decision_id, review_reason, review_deadline_at, failure_reason,
                   source_sheba, destination_sheba
              FROM transfers
             WHERE idempotency_key = ?
            """;

    private static final String SQL_INSERT_TRANSFER =
            """
            INSERT INTO transfers (
                id, source_account_number, dest_account_number, dest_iban,
                source_account_id, dest_account_id, amount, currency, status,
                is_internal, description, idempotency_key, correlation_id,
                risk_decision, risk_score, external_reference, request_hash, created_at, updated_at,
                owner_id, risk_decision_id, review_reason, review_deadline_at, failure_reason,
                source_sheba, destination_sheba
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT (idempotency_key) DO NOTHING
            """;

    private static final String SQL_UPDATE_STATUS =
            """
            UPDATE transfers
               SET status = ?
             WHERE id = ?
               AND status NOT IN ('SETTLED','FAILED','REVERSED','RISK_REJECTED')
               AND version = ?
            """;

    private static final String SQL_UPDATE_RISK =
            """
            UPDATE transfers
               SET risk_decision = ?, risk_score = ?, status = ?, updated_at = now()
             WHERE id = ?
               AND status = 'RISK_CHECKING'
               AND version = ?
            """;

    private static final String SQL_UPDATE_INITIAL_RISK =
            """
            UPDATE transfers
               SET risk_decision = ?, risk_decision_id = ?, status = ?,
                   review_reason = ?, review_deadline_at = ?, failure_reason = NULL
             WHERE id = ?
               AND status = 'RISK_CHECKING'
               AND version = ?
            """;

    private static final String SQL_UPDATE_EXTERNAL_REFERENCE =
            """
            UPDATE transfers
               SET external_reference = COALESCE(?, external_reference),
                   status = ?, updated_at = now()
             WHERE id = ?
               AND status IN ('HOLDING','FUNDS_RESERVED','CLEARING','EXECUTING')
               AND version = ?
            """;

    private static final String SQL_EXISTS_BY_IDEMPOTENCY_KEY =
            "SELECT COUNT(*) FROM transfers WHERE idempotency_key = ?";

    private static final String SQL_INSERT_EVENT =
            """
            INSERT INTO transfer_events (id, transfer_id, event_type, payload, occurred_at)
            VALUES (?, ?, ?, ?::jsonb, ?)
            """;

    private static final String SQL_COUNT_EVENTS =
            "SELECT COUNT(*) FROM transfer_events WHERE transfer_id = ?";

    private static final String SQL_FIND_EVENTS_BY_ID_CURSOR =
            """
            SELECT id, transfer_id, event_type, payload::text, occurred_at
              FROM transfer_events
             WHERE transfer_id = ?
               AND (
                    ?::text IS NULL
                    OR (occurred_at, id) < (?::timestamptz, ?::uuid)
               )
             ORDER BY occurred_at DESC, id DESC
             LIMIT ?
            """;

    private static final RowMapper<Transfer> TRANSFER_ROW_MAPPER = TransferRepository::mapRow;

    private final JdbcTemplate jdbc;

    public TransferRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /* ----------------------------------------------------------------- */

    public Optional<Transfer> findById(UUID id) {
        return jdbc.query(SQL_FIND_BY_ID, TRANSFER_ROW_MAPPER, id).stream().findFirst();
    }

    /** Fetches a transfer only when it belongs to the supplied authenticated owner. */
    public Optional<Transfer> findByIdAndOwnerId(UUID id, UUID ownerId) {
        Objects.requireNonNull(id, "transfer id is required");
        Objects.requireNonNull(ownerId, "owner id is required");
        return jdbc.query(SQL_FIND_BY_ID + " AND owner_id = ?",
                TRANSFER_ROW_MAPPER, id, ownerId).stream().findFirst();
    }

    /**
     * Runs the owner-scoped history query in PostgreSQL. Authorization,
     * normalized filters and keyset pagination are all applied before LIMIT.
     * The caller requests one look-ahead row to detect another page.
     */
    public List<Transfer> findHistory(
            UUID ownerId,
            edu.softwarelab.starter.service.TransferHistoryFilter filter,
            edu.softwarelab.starter.service.TransferHistoryCursor cursor,
            int limit) {
        Objects.requireNonNull(ownerId, "ownerId is required");
        return findHistoryInternal(ownerId, filter, cursor, limit);
    }

    /**
     * Service-to-service read-only transfer history for S6 reconciliation.
     * Callers must authenticate the dedicated S6 service credential before invoking.
     */
    public List<Transfer> findHistoryForService(
            edu.softwarelab.starter.service.TransferHistoryFilter filter,
            edu.softwarelab.starter.service.TransferHistoryCursor cursor,
            int limit) {
        return findHistoryInternal(null, filter, cursor, limit);
    }

    private List<Transfer> findHistoryInternal(
            UUID ownerId,
            edu.softwarelab.starter.service.TransferHistoryFilter filter,
            edu.softwarelab.starter.service.TransferHistoryCursor cursor,
            int limit) {
        Objects.requireNonNull(filter, "history filter is required");
        if (limit < 1 || limit > 201) {
            throw new IllegalArgumentException("history query limit must be between 1 and 201");
        }

        StringBuilder sql = new StringBuilder("""
                SELECT id, source_account_number, dest_account_number, dest_iban,
                       source_account_id, dest_account_id, amount, currency, status,
                       is_internal, description, idempotency_key, correlation_id,
                       risk_decision, risk_score, external_reference,
                       request_hash, created_at, updated_at, version,
                       owner_id, risk_decision_id, review_reason, review_deadline_at, failure_reason,
                   source_sheba, destination_sheba
                  FROM transfers
                 WHERE 1=1
                """);
        List<Object> parameters = new ArrayList<>();
        if (ownerId != null) {
            sql.append(" AND owner_id = ?");
            parameters.add(ownerId);
        }

        if (filter.fromInclusive() != null) {
            sql.append(" AND created_at >= ?");
            parameters.add(filter.fromInclusive());
        }
        if (filter.toExclusive() != null) {
            sql.append(" AND created_at < ?");
            parameters.add(filter.toExclusive());
        }
        if (!filter.statuses().isEmpty()) {
            List<TransferStatus> statuses = filter.statuses().stream().sorted().toList();
            sql.append(" AND status IN (");
            for (int i = 0; i < statuses.size(); i++) {
                if (i > 0) sql.append(", ");
                sql.append("?");
                parameters.add(statuses.get(i).name());
            }
            sql.append(")");
        }
        if (cursor != null) {
            sql.append(" AND (created_at, id) < (?, ?)");
            parameters.add(cursor.createdAt());
            parameters.add(cursor.transferId());
        }

        sql.append(" ORDER BY created_at DESC, id DESC LIMIT ?");
        parameters.add(limit);
        return jdbc.query(sql.toString(), TRANSFER_ROW_MAPPER, parameters.toArray());
    }

    /** Locks the transfer row while a human decision is validated and applied. */
    @Transactional
    public Optional<Transfer> findByIdForUpdate(UUID id) {
        return jdbc.query(SQL_FIND_BY_ID + " FOR UPDATE", TRANSFER_ROW_MAPPER, id)
                .stream().findFirst();
    }

    public Optional<Transfer> findByIdempotencyKey(String idempotencyKey) {
        return jdbc.query(SQL_FIND_BY_IDEMPOTENCY_KEY, TRANSFER_ROW_MAPPER, idempotencyKey)
                .stream()
                .findFirst();
    }

    public List<Transfer> findByStatus(TransferStatus status, int limit) {
        int boundedLimit = Math.max(1, Math.min(limit, 200));
        String sql = SQL_FIND_BY_ID.replace("WHERE id = ?",
                "WHERE status = ? ORDER BY created_at ASC, id ASC LIMIT ?");
        return jdbc.query(sql, TRANSFER_ROW_MAPPER, status.name(), boundedLimit);
    }

    /**
     * Claims timed-out S4 risk checks in the caller's transaction.
     * SKIP LOCKED lets multiple scheduler instances work different transfers.
     */
    public List<Transfer> lockTimedOutRiskChecks(OffsetDateTime cutoff, int limit) {
        if (cutoff == null) throw new IllegalArgumentException("timeout cutoff is required");
        int boundedLimit = Math.max(1, Math.min(limit, 200));
        return jdbc.query("""
                SELECT t.id, t.source_account_number, t.dest_account_number, t.dest_iban,
                       t.source_account_id, t.dest_account_id, t.amount, t.currency, t.status,
                       t.is_internal, t.description, t.idempotency_key, t.correlation_id,
                       t.risk_decision, t.risk_score, t.external_reference,
                       t.request_hash, t.created_at, t.updated_at, t.version,
                       t.owner_id, t.risk_decision_id, t.review_reason, t.review_deadline_at, t.failure_reason,
                       t.source_sheba, t.destination_sheba
                  FROM transfers t
                 WHERE t.status = 'RISK_CHECKING'
                   AND t.risk_decision_id IS NULL
                   AND EXISTS (
                       SELECT 1
                         FROM outbox_messages o
                        WHERE o.aggregate_id = t.id
                          AND o.topic = 'http.s4.risk-assessments'
                          AND o.first_attempted_at IS NOT NULL
                          AND o.first_attempted_at <= ?
                   )
                   AND NOT EXISTS (
                       SELECT 1
                         FROM transfer_events e
                        WHERE e.transfer_id = t.id
                          AND e.event_type = 'RISK_ASSESSMENT_TIMEOUT'
                   )
                 ORDER BY t.created_at ASC, t.id ASC
                 LIMIT ?
                 FOR UPDATE OF t SKIP LOCKED
                """, TRANSFER_ROW_MAPPER, cutoff, boundedLimit);
    }

    /**
     * Claims expired manual reviews in the caller's transaction. A locked row
     * is left for the instance currently applying a callback or another sweep.
     */
    public List<Transfer> lockExpiredManualReviews(OffsetDateTime now, int limit) {
        if (now == null) throw new IllegalArgumentException("expiry instant is required");
        int boundedLimit = Math.max(1, Math.min(limit, 200));
        return jdbc.query("""
                SELECT t.id, t.source_account_number, t.dest_account_number, t.dest_iban,
                       t.source_account_id, t.dest_account_id, t.amount, t.currency, t.status,
                       t.is_internal, t.description, t.idempotency_key, t.correlation_id,
                       t.risk_decision, t.risk_score, t.external_reference,
                       t.request_hash, t.created_at, t.updated_at, t.version,
                       t.owner_id, t.risk_decision_id, t.review_reason, t.review_deadline_at, t.failure_reason,
                       t.source_sheba, t.destination_sheba
                  FROM transfers t
                 WHERE t.status = 'RISK_MANUAL_REVIEW'
                   AND t.review_deadline_at IS NOT NULL
                   AND t.review_deadline_at <= ?
                 ORDER BY t.review_deadline_at ASC, t.id ASC
                 LIMIT ?
                 FOR UPDATE OF t SKIP LOCKED
                """, TRANSFER_ROW_MAPPER, now, boundedLimit);
    }

    @Transactional
    public boolean markManualReviewExpired(UUID id, OffsetDateTime now, long expectedVersion) {
        int rows = jdbc.update("""
                UPDATE transfers
                   SET status = 'FAILED',
                       failure_reason = 'REVIEW_EXPIRED'
                 WHERE id = ?
                   AND status = 'RISK_MANUAL_REVIEW'
                   AND review_deadline_at IS NOT NULL
                   AND review_deadline_at <= ?
                   AND version = ?
                """, id, now, expectedVersion);
        return rows > 0;
    }






    public Optional<String> findResponseSnapshotByIdempotencyKey(String idempotencyKey) {
        return jdbc.query(
                "SELECT response_snapshot::text FROM idempotency_responses WHERE idempotency_key = ?",
                (rs, rowNum) -> rs.getString(1),
                idempotencyKey
        ).stream().findFirst();
    }

    @Transactional
    public void saveResponseSnapshot(String idempotencyKey, UUID transferId, String responseJson) {
        jdbc.update(
                """
                INSERT INTO idempotency_responses (idempotency_key, transfer_id, response_snapshot)
                VALUES (?, ?, ?::jsonb)
                ON CONFLICT (idempotency_key) DO NOTHING
                """,
                idempotencyKey, transferId, responseJson
        );
    }

    /**
     * Acquires a transaction-scoped PostgreSQL advisory lock keyed by the S1 source
     * account UUID so concurrent transfer creations for the same account serialize
     * their daily cumulative limit check and insert under {@code READ COMMITTED}.
     *
     * <p>Must be called inside an active database transaction; PostgreSQL releases
     * the lock automatically on commit or rollback.
     */
    public void lockDailyLimitForSourceAccount(UUID sourceAccountId) {
        if (sourceAccountId == null) throw new IllegalArgumentException("sourceAccountId is required");
        jdbc.query(
                "SELECT pg_advisory_xact_lock(hashtextextended('s3-daily-limit:' || ?, 0))",
                (org.springframework.jdbc.core.ResultSetExtractor<Void>) rs -> null,
                sourceAccountId.toString());
    }

    /**
     * Sums outgoing transfer amounts created on or after {@code sinceInclusive}
     * for one S1 source account UUID, excluding rejected, failed, and reversed rows.
     */
    public BigDecimal sumOutgoingAmountSince(UUID sourceAccountId, OffsetDateTime sinceInclusive) {
        if (sourceAccountId == null) throw new IllegalArgumentException("sourceAccountId is required");
        if (sinceInclusive == null) throw new IllegalArgumentException("sinceInclusive is required");
        BigDecimal total = jdbc.queryForObject("""
                SELECT COALESCE(SUM(amount), 0)
                  FROM transfers
                 WHERE source_account_id = ?
                   AND created_at >= ?
                   AND status NOT IN ('RISK_REJECTED', 'HOLD_FAILED', 'FAILED', 'REVERSED')
                """, BigDecimal.class, sourceAccountId, sinceInclusive);
        return total == null ? BigDecimal.ZERO : total;
    }

    public boolean existsByIdempotencyKey(String idempotencyKey) {
        Integer count = jdbc.queryForObject(SQL_EXISTS_BY_IDEMPOTENCY_KEY, Integer.class, idempotencyKey);
        return count != null && count > 0;
    }

    /**
     * Insert the transfer. Uses {@code ON CONFLICT DO NOTHING} so retries are
     * safe; the returned value is the canonical row read back from the DB.
     */
    @Transactional
    public Transfer save(Transfer t) {
        jdbc.update(
                SQL_INSERT_TRANSFER,
                t.id(),
                t.sourceAccountNumber(),
                t.destAccountNumber(),
                t.destIban(),
                t.sourceAccountId(),
                t.destAccountId(),
                t.amount(),
                t.currency(),
                t.status() == null ? null : t.status().name(),
                t.isInternal(),
                t.description(),
                t.idempotencyKey(),
                t.correlationId(),
                t.riskDecision(),
                t.riskScore(),
                t.externalReference(),
                t.requestHash(),
                t.createdAt(),
                t.updatedAt(),
                t.ownerId(),
                t.riskDecisionId(),
                t.reviewReason(),
                t.reviewDeadlineAt(),
                t.failureReason(),
                t.sourceSheba(),
                t.destinationSheba()
        );
        return findByIdempotencyKey(t.idempotencyKey()).orElseThrow(
                () -> new IllegalStateException("Transfer insert completed but row could not be reloaded"));
    }

    @Transactional
    public boolean updateStatus(UUID id, TransferStatus status, long expectedVersion) {
        int rows = jdbc.update(SQL_UPDATE_STATUS, status.name(), id, expectedVersion);
        log.debug("updateStatus id={} status={} rows={}", id, status, rows);
        return rows > 0;
    }

    @Transactional
    public boolean updateRiskAndStatus(UUID id,
                                       String riskDecision,
                                       Integer riskScore,
                                       TransferStatus newStatus,
                                       long expectedVersion) {
        int rows = jdbc.update(
                SQL_UPDATE_RISK,
                riskDecision,
                riskScore,
                newStatus.name(),
                id,
                expectedVersion
        );
        log.debug("updateRiskAndStatus id={} decision={} score={} status={} rows={}",
                id, riskDecision, riskScore, newStatus, rows);
        return rows > 0;
    }

    @Transactional
    public boolean updateInitialRiskAssessment(UUID id,
                                               UUID decisionId,
                                               String decision,
                                               TransferStatus newStatus,
                                               String reviewReason,
                                               OffsetDateTime reviewDeadlineAt,
                                               long expectedVersion) {
        int rows = jdbc.update(SQL_UPDATE_INITIAL_RISK, decision, decisionId, newStatus.name(),
                reviewReason, reviewDeadlineAt, id, expectedVersion);
        log.debug("updateInitialRiskAssessment id={} decision={} decisionId={} status={} rows={}",
                id, decision, decisionId, newStatus, rows);
        return rows > 0;
    }

    @Transactional
    public boolean updateExternalReferenceAndStatus(UUID id,
                                                    String externalReference,
                                                    TransferStatus newStatus,
                                                    long expectedVersion) {
        int rows = jdbc.update(
                SQL_UPDATE_EXTERNAL_REFERENCE,
                externalReference,
                newStatus.name(),
                id,
                expectedVersion
        );
        log.debug("updateExternalReferenceAndStatus id={} extRef={} status={} rows={}",
                id, externalReference, newStatus, rows);
        return rows > 0;
    }

    /**
     * Registers a Kafka message in the transactional inbox.
     *
     * @return true only for the first delivery; false means it was already
     *         committed by an earlier delivery and must not be applied again.
     */
    @Transactional
    public boolean registerProcessedMessage(String consumerName, UUID messageId, UUID transferId) {
        int inserted = jdbc.update(
                """
                INSERT INTO processed_messages (consumer_name, message_id, transfer_id)
                VALUES (?, ?, ?)
                ON CONFLICT (consumer_name, message_id) DO NOTHING
                """,
                consumerName, messageId, transferId
        );
        if (inserted == 1) {
            return true;
        }
        UUID originalTransferId = jdbc.queryForObject(
                "SELECT transfer_id FROM processed_messages WHERE consumer_name = ? AND message_id = ?",
                UUID.class,
                consumerName,
                messageId
        );
        if (!transferId.equals(originalTransferId)) {
            throw new IllegalStateException(
                    "Kafka message_id was reused for a different transfer: " + messageId);
        }
        return false;
    }

    /** Registers an S2 result and detects message-id reuse across operations or payloads. */
    @Transactional
    public S2ResultInboxRegistration registerS2ResultMessage(
            UUID messageId, UUID operationId, UUID transferId, String payloadHash) {
        int inserted = jdbc.update("""
                INSERT INTO s2_result_inbox (message_id, operation_id, transfer_id, payload_hash)
                VALUES (?, ?, ?, ?)
                ON CONFLICT (message_id) DO NOTHING
                """, messageId, operationId, transferId, payloadHash);
        if (inserted == 1) return S2ResultInboxRegistration.NEW;

        var existing = jdbc.query("""
                SELECT operation_id, transfer_id, payload_hash
                  FROM s2_result_inbox
                 WHERE message_id = ?
                """, (rs, rowNum) -> new S2ResultInboxIdentity(
                rs.getObject("operation_id", UUID.class),
                rs.getObject("transfer_id", UUID.class),
                rs.getString("payload_hash")), messageId).stream().findFirst().orElseThrow(
                () -> new IllegalStateException("S2 result inbox row disappeared after conflict"));
        if (!operationId.equals(existing.operationId())
                || !transferId.equals(existing.transferId())
                || !payloadHash.equals(existing.payloadHash())) {
            return S2ResultInboxRegistration.CONFLICT;
        }
        return S2ResultInboxRegistration.DUPLICATE;
    }

    public enum S2ResultInboxRegistration { NEW, DUPLICATE, CONFLICT }

    private record S2ResultInboxIdentity(UUID operationId, UUID transferId, String payloadHash) { }

    /**
     * Transactional inbox for S5 Webhook deliveries. A duplicate with the same
     * payload is a no-op; reusing the event ID for a different transfer or
     * payload is a protocol conflict (409).
     */
    @Transactional
    public boolean registerProcessedEvent(String consumerName, UUID eventId,
                                          UUID transferId, String payloadHash) {
        int inserted = jdbc.update("""
                INSERT INTO processed_events (consumer_name, event_id, transfer_id, payload_hash)
                VALUES (?, ?, ?, ?)
                ON CONFLICT (consumer_name, event_id) DO NOTHING
                """, consumerName, eventId, transferId, payloadHash);
        if (inserted == 1) return true;

        var existing = jdbc.query("""
                SELECT transfer_id, payload_hash
                  FROM processed_events
                 WHERE consumer_name = ? AND event_id = ?
                """, (rs, rowNum) -> new ProcessedEventIdentity(
                rs.getObject("transfer_id", UUID.class), rs.getString("payload_hash")),
                consumerName, eventId).stream().findFirst().orElseThrow(
                () -> new IllegalStateException("Processed event disappeared after conflict"));
        if (!transferId.equals(existing.transferId()) || !payloadHash.equals(existing.payloadHash())) {
            throw new EventIdReusedException(
                    "X-LabBank-Event-Id was reused with a different transfer or payload");
        }
        return false;
    }

    /**
     * Atomically claims the one allowed final S5 settlement decision for a transfer.
     * The transfer row is already locked by the caller. A second, distinct event
     * cannot enqueue the opposite S2 financial operation.
     */
    @Transactional
    public S5FinalDecisionRegistration registerS5FinalDecision(
            UUID transferId, String decision, UUID eventId, String payloadHash) {
        if (!"SETTLED".equals(decision) && !"FAILED".equals(decision)) {
            throw new IllegalArgumentException("S5 final decision must be SETTLED or FAILED");
        }
        int inserted = jdbc.update("""
                INSERT INTO s5_final_decisions (transfer_id, decision, event_id, payload_hash)
                VALUES (?, ?, ?, ?)
                ON CONFLICT (transfer_id) DO NOTHING
                """, transferId, decision, eventId, payloadHash);
        if (inserted == 1) return S5FinalDecisionRegistration.RECORDED;

        String recordedDecision = jdbc.queryForObject(
                "SELECT decision FROM s5_final_decisions WHERE transfer_id = ?",
                String.class, transferId);
        return decision.equals(recordedDecision)
                ? S5FinalDecisionRegistration.ALREADY_RECORDED
                : S5FinalDecisionRegistration.CONFLICTING_DECISION;
    }

    public enum S5FinalDecisionRegistration {
        RECORDED,
        ALREADY_RECORDED,
        CONFLICTING_DECISION
    }

    private record ProcessedEventIdentity(UUID transferId, String payloadHash) { }

    public static class EventIdReusedException extends RuntimeException {
        public EventIdReusedException(String message) { super(message); }
    }

    /**
     * Serialize at-least-once deliveries globally by delivery_id, including the
     * malformed case where a caller reuses one delivery_id across transfers.
     * The lock is transaction-scoped and held until the callback transaction
     * commits or rolls back.
     */
    @Transactional
    public void lockReviewDelivery(UUID deliveryId) {
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))",
                (rs, rowNum) -> null,
                "s4-review-delivery:" + deliveryId);
    }

    public Optional<ReviewDecisionRecord> findReviewDecisionByDeliveryId(UUID deliveryId) {
        return jdbc.query("""
                SELECT delivery_id, decision_id, transaction_id, decision, evaluated_at,
                       reasons::text, payload_hash, application_status, received_at
                  FROM review_decisions
                 WHERE delivery_id = ?
                """, TransferRepository::mapReviewDecisionRow, deliveryId).stream().findFirst();
    }

    public Optional<ReviewDecisionRecord> findReviewDecisionByDecisionId(UUID decisionId) {
        return jdbc.query("""
                SELECT delivery_id, decision_id, transaction_id, decision, evaluated_at,
                       reasons::text, payload_hash, application_status, received_at
                  FROM review_decisions
                 WHERE decision_id = ?
                 ORDER BY CASE application_status
                              WHEN 'APPLIED' THEN 0
                              WHEN 'LATE' THEN 1
                              ELSE 2
                          END, received_at ASC
                 LIMIT 1
                """, TransferRepository::mapReviewDecisionRow, decisionId).stream().findFirst();
    }

    @Transactional
    public void saveReviewDecision(ReviewDecisionRecord record) {
        jdbc.update("""
                INSERT INTO review_decisions
                    (delivery_id, decision_id, transaction_id, decision, evaluated_at,
                     reasons, payload_hash, application_status)
                VALUES (?, ?, ?, ?, ?, ?::jsonb, ?, ?)
                """,
                record.deliveryId(), record.decisionId(), record.transactionId(),
                record.decision(), record.evaluatedAt(), record.reasonsJson(),
                record.payloadHash(), record.applicationStatus());
    }

    @Transactional
    public void saveEvent(TransferEvent event) {
        jdbc.update(
                SQL_INSERT_EVENT,
                event.id(),
                event.transferId(),
                event.eventType() == null ? null : event.eventType().name(),
                event.payload(),
                event.occurredAt()
        );
    }

    /**
     * Returns a page of events for a transfer, ordered by {@code occurred_at}
     * descending. The opaque cursor is {@code ISO-8601 timestamp|event UUID};
     * pass {@code null} for the first page.
     */
    public List<TransferEvent> findEvents(UUID transferId, String cursorIso, int limit) {
        return jdbc.query(
                SQL_FIND_EVENTS_BY_ID_CURSOR,
                (rs, rowNum) -> mapEventRow(rs),
                transferId,
                cursorIso,
                cursorIso == null ? null : cursorIso.substring(0, cursorIso.lastIndexOf('|')),
                cursorIso == null ? null : UUID.fromString(cursorIso.substring(cursorIso.lastIndexOf('|') + 1)),
                limit
        );
    }

    public int countEvents(UUID transferId) {
        Integer count = jdbc.queryForObject(SQL_COUNT_EVENTS, Integer.class, transferId);
        return count == null ? 0 : count;
    }

    /* ----------------------------------------------------------------- */

    private static Transfer mapRow(ResultSet rs, int rowNum) throws SQLException {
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
                rs.getString("destination_sheba")
        );
    }

    private static ReviewDecisionRecord mapReviewDecisionRow(ResultSet rs, int rowNum) throws SQLException {
        return new ReviewDecisionRecord(
                rs.getObject("delivery_id", UUID.class),
                rs.getObject("decision_id", UUID.class),
                rs.getObject("transaction_id", UUID.class),
                rs.getString("decision"),
                toOffsetDateTime(rs, "evaluated_at"),
                rs.getString("reasons"),
                rs.getString("payload_hash"),
                rs.getString("application_status"),
                toOffsetDateTime(rs, "received_at")
        );
    }

    private static TransferEvent mapEventRow(ResultSet rs) throws SQLException {
        return new TransferEvent(
                rs.getObject("id", UUID.class),
                rs.getObject("transfer_id", UUID.class),
                TransferEventType.valueOf(rs.getString("event_type")),
                rs.getString("payload"),
                toOffsetDateTime(rs, "occurred_at")
        );
    }

    /**
     * Read a {@code TIMESTAMPTZ} column as {@link java.time.OffsetDateTime}.
     * PostgreSQL JDBC returns {@link java.sql.Timestamp} from
     * {@link ResultSet#getTimestamp(String)}; we convert via the JVM default
     * zone to UTC. Prefer {@code rs.getObject(col, OffsetDateTime.class)} when
     * the driver supports it (it does for PG), with a fallback.
     */
    private static OffsetDateTime toOffsetDateTime(ResultSet rs, String column) throws SQLException {
        Object value = rs.getObject(column);
        if (value == null) {
            return null;
        }
        if (value instanceof OffsetDateTime odt) {
            return odt;
        }
        if (value instanceof Timestamp ts) {
            return ts.toInstant().atOffset(ZoneOffset.UTC);
        }
        // Last-resort fallback for unexpected driver behavior.
        return rs.getTimestamp(column).toInstant().atOffset(ZoneOffset.UTC);
    }
}
