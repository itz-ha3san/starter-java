package edu.softwarelab.starter.domain;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/**
 * Durable, write-once S2 transport selection. A transfer cannot switch between
 * Kafka and REST after its first S2 dispatch, including after process restart.
 */
@Repository
public class S2TransportSelectionRepository {
    private final JdbcTemplate jdbc;

    public S2TransportSelectionRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional
    public S2Transport selectOrGet(UUID transferId, S2Transport requested) {
        if (transferId == null || requested == null) {
            throw new IllegalArgumentException("Transfer and requested S2 transport are required");
        }
        jdbc.update("""
                INSERT INTO s2_transfer_transport (transfer_id, transport)
                VALUES (?, ?)
                ON CONFLICT (transfer_id) DO NOTHING
                """, transferId, requested.name());
        return find(transferId).orElseThrow(
                () -> new IllegalStateException("S2 transport selection was not persisted"));
    }

    public Optional<S2Transport> find(UUID transferId) {
        if (transferId == null) throw new IllegalArgumentException("Transfer ID is required");
        return jdbc.query("""
                SELECT transport
                  FROM s2_transfer_transport
                 WHERE transfer_id = ?
                """, (rs, rowNum) -> S2Transport.valueOf(rs.getString(1)), transferId)
                .stream().findFirst();
    }

    /** Legacy transfers are Kafka unless a durable selection says otherwise. */
    public S2Transport findOrDefaultKafka(UUID transferId) {
        return find(transferId).orElse(S2Transport.KAFKA);
    }

    /** Authoritative S5 decision committed by the webhook/inquiry result path. */
    public Optional<String> findS5FinalDecision(UUID transferId) {
        if (transferId == null) throw new IllegalArgumentException("Transfer ID is required");
        return jdbc.query("""
                SELECT decision
                  FROM s5_final_decisions
                 WHERE transfer_id = ?
                """, (rs, rowNum) -> rs.getString(1), transferId)
                .stream().findFirst();
    }

    /**
     * REST work is driven from the same transfer lifecycle state used by Kafka.
     * Terminally rejected REST operations are excluded from automatic replay and
     * left visible for reconciliation rather than being dispatched repeatedly.
     */
    public List<UUID> findRestRecoveryCandidates(int limit) {
        if (limit < 1 || limit > 100) {
            throw new IllegalArgumentException("S2 REST recovery batch size must be between 1 and 100");
        }
        return jdbc.query("""
                SELECT t.id
                  FROM s2_transfer_transport s
                  JOIN transfers t ON t.id = s.transfer_id
                   LEFT JOIN LATERAL (
                       SELECT GREATEST(
                           COALESCE((SELECT MAX(h.updated_at)
                                       FROM s2_hold_operations h
                                      WHERE h.transfer_id = t.id), t.updated_at),
                           COALESCE((SELECT MAX(o.updated_at)
                                       FROM s2_rest_operations o
                                      WHERE o.transfer_id = t.id), t.updated_at),
                           COALESCE((SELECT MAX(e.occurred_at)
                                       FROM transfer_events e
                                      WHERE e.transfer_id = t.id
                                        AND e.event_type IN ('S2_RESULT_UNKNOWN', 'COMPENSATION_STUCK')),
                                    t.updated_at)
                       ) AS last_attempt_at
                   ) recovery ON TRUE
                 WHERE s.transport = 'REST'
                   AND (
                       t.status IN ('RISK_APPROVED', 'HOLDING', 'FUNDS_RESERVED',
                                    'EXECUTING', 'COMPENSATING')
                       OR (t.status = 'CLEARING' AND EXISTS (
                               SELECT 1 FROM s5_final_decisions d
                                WHERE d.transfer_id = t.id
                                  AND d.decision IN ('SETTLED', 'FAILED')
                           ))
                   )
                   AND NOT (
                       t.status = 'COMPENSATING'
                       AND EXISTS (
                           SELECT 1 FROM s2_rest_operations o
                            WHERE o.transfer_id = t.id
                              AND o.operation = 'RELEASE'
                              AND o.status = 'REJECTED'
                       )
                   )
                   AND NOT (
                       t.status = 'CLEARING'
                       AND EXISTS (
                           SELECT 1 FROM s2_rest_operations o
                            WHERE o.transfer_id = t.id
                              AND o.operation = 'CAPTURE'
                              AND o.status = 'REJECTED'
                       )
                   )
                 ORDER BY recovery.last_attempt_at ASC, t.updated_at ASC, t.id ASC
                 LIMIT ?
                """, (rs, rowNum) -> rs.getObject(1, UUID.class), limit);
    }
}
