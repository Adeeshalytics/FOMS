-- The primary key is what makes settlement idempotent: an execution can be recorded only once.
CREATE TABLE settlements (
    execution_id UUID PRIMARY KEY,
    symbol VARCHAR(32) NOT NULL,
    currency VARCHAR(3) NOT NULL,
    buy_client_id VARCHAR(100) NOT NULL,
    sell_client_id VARCHAR(100) NOT NULL,
    quantity BIGINT NOT NULL CHECK (quantity > 0),
    price NUMERIC(20, 8) NOT NULL CHECK (price > 0),
    executed_at TIMESTAMPTZ NOT NULL,
    settled_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

-- Four per settlement: shares and cash for the buyer and the seller. Each asset sums to zero.
CREATE TABLE ledger_entries (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    execution_id UUID NOT NULL REFERENCES settlements(execution_id),
    client_id VARCHAR(100) NOT NULL,
    asset_type VARCHAR(8) NOT NULL CHECK (asset_type IN ('CASH', 'SECURITY')),
    asset VARCHAR(32) NOT NULL,
    amount NUMERIC(38, 8) NOT NULL CHECK (amount <> 0)
);

CREATE INDEX idx_ledger_entries_execution ON ledger_entries (execution_id);
