package edu.softwarelab.starter.domain;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/**
 * Durable bounded work queue for read-only S2 transfer snapshots. Leases make
 * the poller safe across multiple S3 instances and process restarts.
 */
@Repository
public class S2TransferReconciliationRepository {
    private final JdbcTemplate jdbc;

    public S2TransferReconciliationRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional
    public List<Claim> claimDue(int limit, int leaseSeconds) {
        if (limit < 1 || limit > 100 || leaseSeconds < 10 || leaseSeconds > 600) {
            throw new IllegalArgumentException("S2 reconciliation claim bounds are invalid");
        }
        List<DueRow> due = jdbc.query("""
                SELECT q.transfer_id, q.attempt_count
                  FROM s2_transfer_reconciliation_queue q
                  JOIN transfers t ON t.id = q.transfer_id
                 WHERE t.status = 'SETTLED'
                   AND q.next_attempt_at <= now()
                   AND (q.lease_until IS NULL OR q.lease_until <= now())
                 ORDER BY q.next_attempt_at ASC, q.transfer_id ASC
                 LIMIT ?
                 FOR UPDATE OF q SKIP LOCKED
                """, (rs, rowNum) -> new DueRow(
                rs.getObject("transfer_id", UUID.class), rs.getInt("attempt_count")), limit);

        List<Claim> claims = new ArrayList<>(due.size());
        for (DueRow row : due) {
            UUID token = UUID.randomUUID();
            int updated = jdbc.update("""
                    UPDATE s2_transfer_reconciliation_queue
                       SET lease_token = ?,
                           lease_until = now() + (? * INTERVAL '1 second'),
                           updated_at = now()
                     WHERE transfer_id = ?
                       AND (lease_until IS NULL OR lease_until <= now())
                    """, token, leaseSeconds, row.transferId());
            if (updated == 1) {
                claims.add(new Claim(row.transferId(), token, row.attemptCount()));
            }
        }
        return List.copyOf(claims);
    }

    public boolean recordObservation(Claim claim, String state, long nextIntervalMs) {
        if (claim == null || state == null || state.isBlank()
                || nextIntervalMs < 1 || nextIntervalMs > 86_400_000L) {
            throw new IllegalArgumentException("S2 reconciliation observation is invalid");
        }
        return jdbc.update("""
                UPDATE s2_transfer_reconciliation_queue
                   SET last_observed_state = ?,
                       last_observed_at = now(),
                       last_error_code = NULL,
                       attempt_count = 0,
                       next_attempt_at = now() + (? * INTERVAL '1 millisecond'),
                       lease_token = NULL,
                       lease_until = NULL,
                       updated_at = now()
                 WHERE transfer_id = ?
                   AND lease_token = ?
                """, state, nextIntervalMs, claim.transferId(), claim.leaseToken()) == 1;
    }

    public boolean recordFailure(Claim claim, String errorCode, long backoffMs) {
        if (claim == null || errorCode == null || !errorCode.matches("[A-Z0-9_]{1,64}")
                || backoffMs < 1 || backoffMs > 86_400_000L) {
            throw new IllegalArgumentException("S2 reconciliation failure metadata is invalid");
        }
        return jdbc.update("""
                UPDATE s2_transfer_reconciliation_queue
                   SET attempt_count = attempt_count + 1,
                       last_error_code = ?,
                       next_attempt_at = now() + (? * INTERVAL '1 millisecond'),
                       lease_token = NULL,
                       lease_until = NULL,
                       updated_at = now()
                 WHERE transfer_id = ?
                   AND lease_token = ?
                """, errorCode, backoffMs, claim.transferId(), claim.leaseToken()) == 1;
    }

    public boolean complete(Claim claim) {
        if (claim == null) {
            throw new IllegalArgumentException("S2 reconciliation claim is required");
        }
        return jdbc.update("""
                DELETE FROM s2_transfer_reconciliation_queue
                 WHERE transfer_id = ?
                   AND lease_token = ?
                """, claim.transferId(), claim.leaseToken()) == 1;
    }

    private record DueRow(UUID transferId, int attemptCount) { }

    public record Claim(UUID transferId, UUID leaseToken, int attemptCount) { }
}
