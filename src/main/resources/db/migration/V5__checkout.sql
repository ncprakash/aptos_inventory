-- V5: checkout saga, orders and shipments.

-- Products need a price so checkout knows how much to charge.
ALTER TABLE skus ADD COLUMN price_cents BIGINT NOT NULL DEFAULT 1000 CHECK (price_cents > 0);
UPDATE skus SET price_cents = 299900 WHERE id = 'SKU-SHOE';
UPDATE skus SET price_cents =  29900 WHERE id = 'SKU-SOCK';
UPDATE skus SET price_cents =  49900 WHERE id = 'SKU-BOTTLE';
UPDATE skus SET price_cents = 999900 WHERE id = 'SKU-HOT';

-- One row per checkout = the saga's persisted state.
-- status is the "order state" the problem statement talks about:
--   PAYMENT_PENDING -> PAID -> CONFIRMED          (happy path)
--   PAYMENT_PENDING -> PAYMENT_DECLINED           (undo: stock released)
--   PAYMENT_PENDING -> PAYMENT_UNKNOWN            (timeout: stock kept, resolved later)
--   PAID            -> FAILED                     (undo after payment: refund + release)
-- reservation_id is UNIQUE: one reservation can be checked out only once.
CREATE TABLE checkouts (
    id              UUID        PRIMARY KEY DEFAULT gen_random_uuid(),
    reservation_id  UUID        NOT NULL UNIQUE REFERENCES reservations(id),
    status          TEXT        NOT NULL CHECK (status IN
                        ('PAYMENT_PENDING', 'PAID', 'CONFIRMED',
                         'PAYMENT_DECLINED', 'PAYMENT_UNKNOWN', 'FAILED')),
    amount_cents    BIGINT      NOT NULL CHECK (amount_cents > 0),
    failure_reason  TEXT,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- A confirmed order. checkout_id UNIQUE: a checkout produces at most one order.
CREATE TABLE orders (
    id           UUID        PRIMARY KEY DEFAULT gen_random_uuid(),
    checkout_id  UUID        NOT NULL UNIQUE REFERENCES checkouts(id),
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- One shipment per fulfilment node used by the order.
CREATE TABLE shipments (
    id        UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    order_id  UUID NOT NULL REFERENCES orders(id),
    node_id   TEXT NOT NULL REFERENCES nodes(id),
    UNIQUE (order_id, node_id)
);

CREATE TABLE shipment_lines (
    shipment_id  UUID NOT NULL REFERENCES shipments(id),
    sku_id       TEXT NOT NULL REFERENCES skus(id),
    qty          INT  NOT NULL CHECK (qty > 0),
    PRIMARY KEY (shipment_id, sku_id)
);
