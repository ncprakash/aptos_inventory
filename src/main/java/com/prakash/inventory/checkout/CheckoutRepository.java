package com.prakash.inventory.checkout;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.util.Optional;
import java.util.UUID;

/** SQL for the checkouts table: the saga's persisted state. */
@Repository
public class CheckoutRepository {

    public record CheckoutRow(UUID id, UUID reservationId, String status,
                              long amountCents, String failureReason) {}

    private static final RowMapper<CheckoutRow> MAPPER = (rs, n) -> new CheckoutRow(
            rs.getObject("id", UUID.class),
            rs.getObject("reservation_id", UUID.class),
            rs.getString("status"),
            rs.getLong("amount_cents"),
            rs.getString("failure_reason"));

    private final JdbcTemplate jdbc;

    public CheckoutRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Start a checkout. Written BEFORE we call the payment provider (so a crash can be recovered). */
    public CheckoutRow insertPending(UUID reservationId, long amountCents) {
        return jdbc.queryForObject("""
                INSERT INTO checkouts (reservation_id, status, amount_cents)
                VALUES (?, 'PAYMENT_PENDING', ?)
                RETURNING id, reservation_id, status, amount_cents, failure_reason
                """, MAPPER, reservationId, amountCents);
    }

    public Optional<CheckoutRow> findById(UUID id) {
        return jdbc.query("""
                SELECT id, reservation_id, status, amount_cents, failure_reason
                  FROM checkouts WHERE id = ?
                """, MAPPER, id).stream().findFirst();
    }

    public Optional<CheckoutRow> findByReservation(UUID reservationId) {
        return jdbc.query("""
                SELECT id, reservation_id, status, amount_cents, failure_reason
                  FROM checkouts WHERE reservation_id = ?
                """, MAPPER, reservationId).stream().findFirst();
    }

    /**
     * Move the saga to its next state, but ONLY if it is still in `from`.
     * Returns false if someone else already moved it: the caller then backs off.
     */
    public boolean transition(UUID id, String from, String to, String reason) {
        return jdbc.update("""
                UPDATE checkouts
                   SET status = ?, failure_reason = COALESCE(?, failure_reason), updated_at = now()
                 WHERE id = ? AND status = ?
                """, to, reason, id, from) == 1;
    }
}
