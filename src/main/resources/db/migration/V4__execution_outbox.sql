-- One event per execution, saved in the same transaction as the execution and sent to Kafka afterwards.
CREATE TABLE outbox_events (
    execution_id UUID PRIMARY KEY REFERENCES executions(id),
    message_key VARCHAR(32) NOT NULL,
    payload JSONB NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    published_at TIMESTAMPTZ
);

-- Stays small however many events have been published.
CREATE INDEX idx_outbox_unpublished ON outbox_events (created_at) WHERE published_at IS NULL;

-- Executions from before this table existed must be settled too.
INSERT INTO outbox_events (execution_id, message_key, payload, created_at)
SELECT e.id, i.symbol,
       jsonb_build_object('version', 1, 'executionId', e.id, 'symbol', i.symbol, 'currency', i.currency,
                          'buyOrderId', b.id, 'sellOrderId', s.id, 'buyClientId', b.client_id, 'sellClientId', s.client_id,
                          'quantity', e.quantity, 'price', e.execution_price::text,
                          'executedAt', to_char(e.executed_at AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"')),
       e.executed_at
FROM executions e
JOIN instruments i ON i.id = e.instrument_id
JOIN orders b ON b.id = e.buy_order_id
JOIN orders s ON s.id = e.sell_order_id;
