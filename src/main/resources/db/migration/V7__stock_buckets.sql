-- V7: Level 3 hot-SKU buckets.
-- A hot SKU's stock at one node can be split over several rows ("buckets"), so buyers
-- lock DIFFERENT rows instead of queueing on one. Normal SKUs keep a single row: bucket 0.
-- Rules stay per row: the CHECK (reserved <= on_hand - safety_stock) holds for every bucket,
-- and safety stock lives in bucket 0 only.

ALTER TABLE reservation_lines DROP CONSTRAINT reservation_lines_sku_id_node_id_fkey;

ALTER TABLE inventory ADD COLUMN bucket SMALLINT NOT NULL DEFAULT 0 CHECK (bucket >= 0);
ALTER TABLE inventory DROP CONSTRAINT inventory_pkey;
ALTER TABLE inventory ADD PRIMARY KEY (sku_id, node_id, bucket);

-- A hold remembers WHICH bucket it took from, so release/sale go back to the same row.
ALTER TABLE reservation_lines ADD COLUMN bucket SMALLINT NOT NULL DEFAULT 0;
ALTER TABLE reservation_lines
    ADD FOREIGN KEY (sku_id, node_id, bucket) REFERENCES inventory (sku_id, node_id, bucket);
