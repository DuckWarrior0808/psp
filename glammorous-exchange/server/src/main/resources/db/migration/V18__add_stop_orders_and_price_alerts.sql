CREATE TABLE stop_orders (
    id UUID PRIMARY KEY,
    account_id UUID NOT NULL REFERENCES accounts (id),
    instrument_id UUID NOT NULL REFERENCES instruments (id),
    side VARCHAR(4) NOT NULL CHECK (side IN ('BUY', 'SELL')),
    quantity BIGINT NOT NULL CHECK (quantity > 0),
    trigger_price NUMERIC(20,8) NOT NULL CHECK (trigger_price > 0),
    limit_price NUMERIC(20,8) NOT NULL CHECK (limit_price > 0),
    days INTEGER NOT NULL CHECK (days BETWEEN 1 AND 90),
    after_trade_id BIGINT NOT NULL DEFAULT 0,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    expires_at TIMESTAMPTZ NOT NULL,
    status VARCHAR(10) NOT NULL DEFAULT 'WAITING'
        CHECK (status IN ('WAITING', 'TRIGGERED', 'REJECTED', 'CANCELLED', 'EXPIRED')),
    result_order_id UUID REFERENCES exchange_orders (id),
    failure_code TEXT,
    idempotency_key VARCHAR(128),
    UNIQUE (account_id, idempotency_key)
);

CREATE INDEX stop_orders_pending_idx ON stop_orders (created_at, id) WHERE status = 'WAITING';

CREATE TABLE price_alerts (
    id UUID PRIMARY KEY,
    account_id UUID NOT NULL REFERENCES accounts (id),
    instrument_id UUID NOT NULL REFERENCES instruments (id),
    direction VARCHAR(5) NOT NULL CHECK (direction IN ('ABOVE', 'BELOW')),
    target_price NUMERIC(20,8) NOT NULL CHECK (target_price > 0),
    after_trade_id BIGINT NOT NULL DEFAULT 0,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    triggered_trade_id BIGINT REFERENCES trades (id),
    cancelled BOOLEAN NOT NULL DEFAULT FALSE
);

CREATE INDEX price_alert_pending_idx ON price_alerts (created_at, id)
    WHERE triggered_trade_id IS NULL AND NOT cancelled;

