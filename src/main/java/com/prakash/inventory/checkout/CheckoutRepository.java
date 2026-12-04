package com.prakash.inventory.checkout;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** SQL for the checkouts table: the saga's persisted state. */
@Repository
public class CheckoutRepository {

    public record CheckoutRow(UUID id, UUID reservationId, String status,
                              long amountCents, String failureReason) {}

    private static final String COLUMNS = "id, reservation_id, status, amount_cents, failure_reason";

    private static final RowMapper<CheckoutRow> MAPPER = (rs, n) -> new CheckoutRow(
            rs.getObject("id", UUID.class),
            rs.getObject("reservation_id", UUID.class),
            rs.getString("status"),
            rs.getLong("amount_cents"),
            rs.getString("failure_reason"));

    private final JdbcTemplate jdbc;
    private final int graceSeconds;
    private final int backoffSeconds;

    public CheckoutRepository(JdbcTemplate jdbc,
                              @Value("${app.recovery.grace-seconds:30}") int graceSeconds,
                              @Value("${app.recovery.backoff-seconds:5}") int backoffSeconds) {
        this.jdbc = jdbc;
        this.graceSeconds = graceSeconds;
        this.backoffSeconds = backoffSeconds;
    }

    /**
     * Start a checkout. Written BEFORE we call the payment provider (so a crash can be recovered).
     * next_check_at = now + grace: the recovery worker leaves it alone while this request is still working.
     */
    public CheckoutRow insertPending(UUID reservationId, long amountCents) {
        return jdbc.queryForObject("""
                INSERT INTO checkouts (reservation_id, status, amount_cents, next_check_at)
                VALUES (?, 'PAYMENT_PENDING', ?, now() + make_interval(secs => ?))
                RETURNING %s
                """.formatted(COLUMNS), MAPPER, reservationId, amountCents, graceSeconds);
    }

    public Optional<CheckoutRow> findById(UUID id) {
        return jdbc.query("SELECT " + COLUMNS + " FROM checkouts WHERE id = ?", MAPPER, id)
                .stream().findFirst();
    }

    public Optional<CheckoutRow> findByReservation(UUID reservationId) {
        return jdbc.query("SELECT " + COLUMNS + " FROM checkouts WHERE reservation_id = ?", MAPPER, reservationId)
                .stream().findFirst();
    }

    /**
     * Move the saga to its next state, but ONLY if it is still in `from`.
     * Returns false if someone else already moved it: the caller then backs off.
     * Also gives the row a fresh grace period, so the recovery worker does not
     * jump in while this request is still finishing the next step.
     */
    public boolean transition(UUID id, String from, String to, String reason) {
        return jdbc.update("""
                UPDATE checkouts
                   SET status = ?, failure_reason = COALESCE(?, failure_reason), updated_at = now(),
                       next_check_at = now() + make_interval(secs => ?)
                 WHERE id = ? AND status = ?
                """, to, reason, graceSeconds, id, from) == 1;
    }

    /**
     * Recovery worker: claim up to `limit` unfinished checkouts that are due.
     *
     * One atomic statement does "find + lease":
     *   - FOR UPDATE SKIP LOCKED: two replicas running this at the same moment get DIFFERENT rows;
     *   - next_check_at is pushed forward (backoff = base * 2^attempts, max 5 min), so the row is
     *     not picked up again until that time, even by the other replica. If we crash while
     *     working on it, the lease simply runs out and someone retries it.
     */
    public List<CheckoutRow> claimDue(int limit) {
        return jdbc.query("""
                UPDATE checkouts c
                   SET attempts = c.attempts + 1,
                       next_check_at = now() + make_interval(secs =>
                           LEAST(300, ? * power(2, LEAST(c.attempts, 10)))::double precision)
                 WHERE c.id IN (
                        SELECT id FROM checkouts
                         WHERE status IN ('PAYMENT_PENDING', 'PAYMENT_UNKNOWN', 'PAID')
                           AND next_check_at <= now()
                         ORDER BY next_check_at
                         LIMIT ?
                         FOR UPDATE SKIP LOCKED)
                RETURNING %s
                """.formatted(COLUMNS), MAPPER, backoffSeconds, limit);
    }
}
