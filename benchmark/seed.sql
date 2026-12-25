-- Repeatable data: fixed random seed, fixed timestamps and derived IDs give the same rows every time.
-- psql variable "orders" sets how many historical orders to create.
SELECT setseed(0.42);

INSERT INTO instruments (id, symbol, name, asset_type, currency)
SELECT md5('S' || g)::uuid, 'S' || g, 'Stock ' || g, 'EQUITY', 'USD' FROM generate_series(1, 100) g;
INSERT INTO instruments (id, symbol, name, asset_type, currency)
SELECT md5('SWEEP' || g)::uuid, 'SWEEP' || g, 'Sweep target ' || g, 'EQUITY', 'USD' FROM generate_series(1, 55) g;

-- About 1% of orders are active. power(random(), 3) skews volume towards S1, the busiest instrument.
-- Active bids rest at 95.00-99.99 and asks at 100.01-105.00, so the seeded book is never crossed.
INSERT INTO orders (id, client_id, client_order_id, instrument_id, side, order_type, original_quantity, filled_quantity,
                    limit_price, average_execution_price, status, accepted_at, created_at, updated_at)
SELECT md5('order' || g)::uuid, 'client-' || g % 5000, 'seed-' || g, md5('S' || instrument)::uuid, side, 'LIMIT', 100,
       CASE WHEN active THEN 0 ELSE 100 END, price, CASE WHEN active THEN NULL ELSE price END,
       CASE WHEN active THEN 'ACCEPTED' ELSE 'FILLED' END, at, at, at
FROM (SELECT g, instrument, side, active, at,
             CASE side WHEN 'BUY' THEN 100 - offset_cents / 100.0 ELSE 100 + offset_cents / 100.0 END AS price
      FROM (SELECT g, 1 + floor(100 * power(random(), 3))::int AS instrument,
                   CASE WHEN random() < 0.5 THEN 'BUY' ELSE 'SELL' END AS side,
                   random() < 0.01 AS active,
                   1 + floor(500 * random())::int AS offset_cents,
                   timestamptz '2026-01-01 00:00:00Z' + g * interval '1 second' AS at
            FROM generate_series(1, :orders) g) randomised) priced;

-- One small book per sweep, because a sweep uses up what it matches: 300 bids and 300 asks each.
INSERT INTO orders (id, client_id, client_order_id, instrument_id, side, order_type, original_quantity, limit_price, status, accepted_at)
SELECT md5('sweep' || i || side || n)::uuid, 'maker', 'sweep-' || i || side || n, md5('SWEEP' || i)::uuid, side, 'LIMIT', 1,
       CASE side WHEN 'BUY' THEN 100 - n / 100.0 ELSE 100 + n / 100.0 END, 'ACCEPTED', timestamptz '2026-02-01 00:00:00Z' + n * interval '1 second'
FROM generate_series(1, 55) i, unnest(ARRAY['BUY', 'SELL']) side, generate_series(1, 300) n;

VACUUM ANALYZE instruments;
VACUUM ANALYZE orders;
CHECKPOINT;
