ALTER TABLE exchange_orders
    ADD COLUMN idempotency_key VARCHAR(128),
    ADD COLUMN reservation_managed BOOLEAN NOT NULL DEFAULT FALSE,
    ADD UNIQUE (trader_id, idempotency_key);

