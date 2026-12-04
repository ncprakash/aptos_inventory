-- V4: demo seed data.
-- Every row exists to demo a specific behaviour (see comments).
-- Trade-off: real systems load demo data only in dev/test, not in prod migrations.
-- Order matters: nodes and skus first, because inventory's foreign keys need them.

INSERT INTO nodes (id, type, name, lat, lon) VALUES
    ('WH-BLR', 'WAREHOUSE', 'Bengaluru Warehouse', 12.97, 77.59),
    ('WH-DEL', 'WAREHOUSE', 'Delhi Warehouse',     28.61, 77.21),
    ('ST-MUM', 'STORE',     'Mumbai Store',        19.08, 72.88),
    ('ST-CHN', 'STORE',     'Chennai Store',       13.08, 80.27),
    ('ST-KOL', 'STORE',     'Kolkata Store',       22.57, 88.36);

INSERT INTO skus (id, name) VALUES
    ('SKU-SHOE',   'Running Shoe'),
    ('SKU-SOCK',   'Sports Socks'),
    ('SKU-BOTTLE', 'Water Bottle'),
    ('SKU-HOT',    'Limited Edition Sneaker');

INSERT INTO inventory (sku_id, node_id, on_hand, safety_stock) VALUES
    ('SKU-SHOE',   'WH-BLR', 100, 0),  -- happy path: plenty of stock
    ('SKU-SHOE',   'ST-MUM',   5, 1),  -- store keeps a buffer: only 4 sellable
    ('SKU-SOCK',   'WH-DEL', 200, 0),  -- socks not in Bengaluru: shoe+sock => split shipment
    ('SKU-SOCK',   'ST-KOL',  10, 2),
    ('SKU-BOTTLE', 'ST-CHN',  20, 2),
    ('SKU-BOTTLE', 'WH-BLR',  50, 0),  -- same item in 2 places: allocation picks the nearer one
    ('SKU-HOT',    'WH-BLR',  10, 0);  -- concurrency demo: many buyers fight over 10 units
