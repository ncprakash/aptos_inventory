package com.prakash.inventory.reservation;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.OffsetDateTime;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

/** Writes the hold "receipt": one reservations row + its reservation_lines. */
@Repository
public class ReservationRepository {

    private final JdbcTemplate jdbc;

    public ReservationRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Result of inserting the header: the id and expiry Postgres generated. */
    public record Created(UUID id, OffsetDateTime expiresAt) {}

    /**
     * Insert an ACTIVE hold. expires_at is computed by the DATABASE clock
     * (now() + N seconds), so both replicas always agree on the time.
     * RETURNING gives us the generated id and expiry in the same round trip.
     */
    public Created insertActive(double shipLat, double shipLon, int holdSeconds) {
        return jdbc.queryForObject("""
                INSERT INTO reservations (status, expires_at, ship_lat, ship_lon)
                VALUES ('ACTIVE', now() + make_interval(secs => ?), ?, ?)
                RETURNING id, expires_at
                """,
                (rs, rowNum) -> new Created(
                        rs.getObject("id", UUID.class),
                        rs.getObject("expires_at", OffsetDateTime.class)),
                holdSeconds, shipLat, shipLon);
    }

    public void insertLine(UUID reservationId, String skuId, String nodeId, int qty) {
        jdbc.update("""
                INSERT INTO reservation_lines (reservation_id, sku_id, node_id, qty)
                VALUES (?, ?, ?, ?)
                """, reservationId, skuId, nodeId, qty);
    }

    /** One held line, used when releasing stock. */
    public record HeldLine(String skuId, String nodeId, int qty) {}

    /**
     * Lock up to `limit` ACTIVE holds whose time is up.
     *
     * FOR UPDATE      = lock these reservation rows until our transaction ends.
     * SKIP LOCKED     = if the OTHER replica's worker already locked a row, skip it
     *                   instead of waiting. So two workers split the work and never
     *                   expire the same hold twice, and never block each other.
     * Only ACTIVE: CHECKING_OUT holds are never expired mid-payment.
     * The partial index idx_reservations_active_expiry makes this query cheap.
     */
    public List<UUID> lockExpiredActive(int limit) {
        return jdbc.query("""
                SELECT id
                  FROM reservations
                 WHERE status = 'ACTIVE'
                   AND expires_at < now()
                 ORDER BY expires_at
                 LIMIT ?
                 FOR UPDATE SKIP LOCKED
                """,
                (rs, n) -> rs.getObject("id", UUID.class),
                limit);
    }

    /** Total held qty per (sku, node) across the given reservations, sorted for lock order. */
    public List<HeldLine> sumLines(List<UUID> reservationIds) {
        if (reservationIds.isEmpty()) {
            return List.of();
        }
        String placeholders = String.join(",", Collections.nCopies(reservationIds.size(), "?"));
        return jdbc.query("""
                SELECT sku_id, node_id, SUM(qty) AS qty
                  FROM reservation_lines
                 WHERE reservation_id IN (%s)
                 GROUP BY sku_id, node_id
                 ORDER BY sku_id, node_id
                """.formatted(placeholders),
                (rs, n) -> new HeldLine(rs.getString("sku_id"), rs.getString("node_id"), rs.getInt("qty")),
                reservationIds.toArray());
    }

    /** Move holds from one status to another (e.g. ACTIVE -> EXPIRED). */
    public int changeStatus(List<UUID> reservationIds, String from, String to) {
        if (reservationIds.isEmpty()) {
            return 0;
        }
        String placeholders = String.join(",", Collections.nCopies(reservationIds.size(), "?"));
        Object[] args = new Object[reservationIds.size() + 2];
        args[0] = to;
        args[1] = from;
        for (int i = 0; i < reservationIds.size(); i++) {
            args[i + 2] = reservationIds.get(i);
        }
        return jdbc.update("""
                UPDATE reservations SET status = ?
                 WHERE status = ? AND id IN (%s)
                """.formatted(placeholders), args);
    }
}
