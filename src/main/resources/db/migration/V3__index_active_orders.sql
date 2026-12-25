-- Matching, order-book reads and active counts only need active orders, a small share of the table.
-- side comes before price because every matching query fixes the side and then reads prices in order.
CREATE INDEX idx_orders_active_book ON orders (instrument_id, side, limit_price, accepted_at, id)
    WHERE status IN ('ACCEPTED', 'PARTIALLY_FILLED');

-- Still needed to count all orders of an instrument.
CREATE INDEX idx_orders_instrument ON orders (instrument_id);

-- Replaced by the two above.
DROP INDEX idx_orders_instrument_status_time;

-- Duplicates the index behind uk_orders_client_order.
DROP INDEX idx_orders_client_order;
