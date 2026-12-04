-- V2: customer holds on stock.
-- reservations      = header, one row per cart hold
-- reservation_lines = one row per (item, node) being held

CREATE TABLE reservations (
    id          UUID             PRIMARY KEY DEFAULT gen_random_uuid(),
    status      TEXT             NOT NULL
                CHECK (status IN ('ACTIVE', 'CHECKING_OUT', 'CONSUMED', 'RELEASED', 'EXPIRED')),
    expires_at  TIMESTAMPTZ      NOT NULL,
    ship_lat    DOUBLE PRECISION NOT NULL CHECK (ship_lat BETWEEN -90 AND 90),
    ship_lon    DOUBLE PRECISION NOT NULL CHECK (ship_lon BETWEEN -180 AND 180),
    created_at  TIMESTAMPTZ      NOT NULL DEFAULT now()
);

CREATE TABLE reservation_lines (
    reservation_id  UUID NOT NULL REFERENCES reservations(id),
    sku_id          TEXT NOT NULL,
    node_id         TEXT NOT NULL,
    qty             INT  NOT NULL CHECK (qty > 0),
    PRIMARY KEY (reservation_id, sku_id, node_id),
    FOREIGN KEY (sku_id, node_id) REFERENCES inventory(sku_id, node_id)
);

-- The expiry worker asks "which ACTIVE holds are past expires_at?" every few seconds.
-- Partial index: only ACTIVE rows are in it, so it stays small and fast.
CREATE INDEX idx_reservations_active_expiry
    ON reservations (expires_at)
    WHERE status = 'ACTIVE';
