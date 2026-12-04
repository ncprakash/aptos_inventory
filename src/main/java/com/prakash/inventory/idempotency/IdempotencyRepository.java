package com.prakash.inventory.idempotency;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

/** SQL for the idempotency_keys table (V3). */
@Repository
public class IdempotencyRepository {

    /** One row of idempotency_keys. responseCode/responseBody are null while IN_PROGRESS. */
    public record Row(String endpoint, String requestHash, String status,
                      Integer responseCode, String responseBody) {}

    private final JdbcTemplate jdbc;

    public IdempotencyRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Try to become the ONE caller that executes this key.
     *
     * - New key: the INSERT succeeds -> we own it (returns true).
     * - Key exists: the PRIMARY KEY makes the INSERT conflict. We only take it over
     *   if it is IN_PROGRESS and older than staleSeconds (its owner probably
     *   crashed, e.g. kill -9). Otherwise nothing changes (returns false).
     *
     * Two replicas racing on the same new key: Postgres lets exactly one INSERT win.
     * created_at doubles as "claimed at" and is reset on takeover.
     */
    public boolean tryClaim(String key, String endpoint, String requestHash, int staleSeconds) {
        int rows = jdbc.update("""
                INSERT INTO idempotency_keys (key, endpoint, request_hash, status)
                VALUES (?, ?, ?, 'IN_PROGRESS')
                ON CONFLICT (key) DO UPDATE
                   SET created_at = now()
                 WHERE idempotency_keys.status = 'IN_PROGRESS'
                   AND idempotency_keys.endpoint = EXCLUDED.endpoint
                   AND idempotency_keys.request_hash = EXCLUDED.request_hash
                   AND idempotency_keys.created_at < now() - make_interval(secs => ?)
                """, key, endpoint, requestHash, staleSeconds);
        return rows == 1;
    }

    /**
     * Save the final response. Only succeeds while the key is still IN_PROGRESS:
     * if some other execution already finished it, this returns false and the
     * caller rolls back its own work, so the action can never take effect twice.
     */
    public boolean markDone(String key, int responseCode, String responseBody) {
        int rows = jdbc.update("""
                UPDATE idempotency_keys
                   SET status = 'DONE', response_code = ?, response_body = ?
                 WHERE key = ? AND status = 'IN_PROGRESS'
                """, responseCode, responseBody, key);
        return rows == 1;
    }

    public Optional<Row> find(String key) {
        List<Row> rows = jdbc.query("""
                SELECT endpoint, request_hash, status, response_code, response_body
                  FROM idempotency_keys WHERE key = ?
                """,
                (rs, n) -> new Row(
                        rs.getString("endpoint"),
                        rs.getString("request_hash"),
                        rs.getString("status"),
                        (Integer) rs.getObject("response_code"),
                        rs.getString("response_body")),
                key);
        return rows.stream().findFirst();
    }

    /** Forget an IN_PROGRESS key after an unexpected crash-free failure, so the client can retry. */
    public void deleteInProgress(String key) {
        jdbc.update("DELETE FROM idempotency_keys WHERE key = ? AND status = 'IN_PROGRESS'", key);
    }
}
