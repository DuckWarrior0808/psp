ALTER TABLE exchange_orders
    ADD COLUMN initial_filled_quantity BIGINT NOT NULL DEFAULT 0
    CHECK (initial_filled_quantity BETWEEN 0 AND filled_quantity);

CREATE TABLE trades (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    instrument_id UUID NOT NULL REFERENCES instruments (id),
    buy_order_id UUID NOT NULL REFERENCES exchange_orders (id),
    sell_order_id UUID NOT NULL REFERENCES exchange_orders (id),
    price NUMERIC(20, 8) NOT NULL CHECK (price > 0),
    quantity BIGINT NOT NULL CHECK (quantity > 0),
    executed_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    CHECK (buy_order_id <> sell_order_id)
);

CREATE INDEX trades_instrument_time_idx ON trades (instrument_id, executed_at, id);

