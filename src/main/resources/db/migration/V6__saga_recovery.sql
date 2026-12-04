-- V6: let a background worker finish (or undo) checkouts that got stuck.
--
-- A checkout can be left half-way for two reasons:
--   1. the payment provider timed out          -> status PAYMENT_UNKNOWN
--   2. the app crashed (kill -9) mid-saga      -> status PAYMENT_PENDING or PAID, nobody working on it
--
-- next_check_at = "do not look at this row before this time".
--   * a live request pushes it a little into the future, so the worker does not
--     grab a checkout that a replica is still processing right now;
--   * when the worker picks a row up it pushes it further (a lease + backoff),
--     so the other replica does not pick the same row at the same time.
-- attempts = how many times the worker tried (used for exponential backoff).
ALTER TABLE checkouts
    ADD COLUMN next_check_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    ADD COLUMN attempts      INT         NOT NULL DEFAULT 0;

-- Only unfinished checkouts are ever searched, so index only those (small and fast).
CREATE INDEX idx_checkouts_unresolved
    ON checkouts (next_check_at)
    WHERE status IN ('PAYMENT_PENDING', 'PAYMENT_UNKNOWN', 'PAID');
