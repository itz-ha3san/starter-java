package edu.softwarelab.starter.domain;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/**
 * Immutable per-transfer selection of the financial S2 transport.
 * Historical rows are backfilled to KAFKA by V14; absent rows are treated as
 * KAFKA by read-only compatibility paths.
 */
@Repository
public class S2TransferTransportRepository {
    private final JdbcTemplate jdbc;

    public S2TransferTransportRepository(JdbcTemplate jdbc) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc is required");
    }

    @Transactional
    public Transport selectForTransfer(UUID transferId, Transport configuredTransport) {
        Objects.requireNonNull(transferId, "transferId is required");
        Objects.requireNonNull(configuredTransport, "configured transport is required");
        try {
            jdbc.queryForObject("SELECT id FROM transfers WHERE id = ? FOR UPDATE", UUID.class, transferId);
        } catch (EmptyResultDataAccessException ex) {
            throw new IllegalArgumentException("Cannot select S2 transport for an unknown transfer", ex);
        }
        jdbc.update("""
                INSERT INTO s2_transfer_transport (transfer_id, transport)
                VALUES (?, ?)
                ON CONFLICT (transfer_id) DO NOTHING
                """, transferId, configuredTransport.name());
        return find(transferId).orElseThrow(
                () -> new IllegalStateException("S2 transport selection was not persisted"));
    }

    public Optional<Transport> find(UUID transferId) {
        if (transferId == null) throw new IllegalArgumentException("transferId is required");
        return jdbc.query("""
                SELECT transport
                  FROM s2_transfer_transport
                 WHERE transfer_id = ?
                """, (rs, rowNum) -> Transport.valueOf(rs.getString("transport")),
                transferId).stream().findFirst();
    }

    /** Legacy rows without a selection are conservatively Kafka-only. */
    public Transport findOrDefaultKafka(UUID transferId) {
        return find(transferId).orElse(Transport.KAFKA);
    }

    public boolean isRest(UUID transferId) {
        return findOrDefaultKafka(transferId) == Transport.REST;
    }

    /** Bounded scan for transfers which the REST Saga coordinator is allowed to advance. */
    public List<UUID> findRestTransferIds(List<TransferStatus> statuses, int limit) {
        if (statuses == null || statuses.isEmpty() || statuses.stream().anyMatch(Objects::isNull)
                || limit < 1 || limit > 200) {
            throw new IllegalArgumentException("REST Saga candidate query bounds are invalid");
        }
        String placeholders = String.join(",", java.util.Collections.nCopies(statuses.size(), "?"));
        String sql = """
                SELECT t.id
                  FROM transfers t
                  JOIN s2_transfer_transport s ON s.transfer_id = t.id
                 WHERE s.transport = 'REST'
                   AND t.status IN (%s)
                 ORDER BY t.updated_at ASC, t.id ASC
                 LIMIT ?
                """.formatted(placeholders);
        List<Object> parameters = new ArrayList<>();
        statuses.forEach(status -> parameters.add(status.name()));
        parameters.add(limit);
        return jdbc.query(sql, (rs, rowNum) -> rs.getObject(1, UUID.class), parameters.toArray());
    }

    public static Transport parse(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("s2.transport must be KAFKA or REST");
        }
        try {
            return Transport.valueOf(value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("Unsupported s2.transport; expected KAFKA or REST", ex);
        }
    }

    public enum Transport {
        KAFKA,
        REST
    }
}
