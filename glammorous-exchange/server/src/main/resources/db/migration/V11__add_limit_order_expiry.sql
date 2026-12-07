ALTER TABLE exchange_orders
    ADD COLUMN expiry_days INTEGER CHECK (expiry_days BETWEEN 1 AND 90),
    ADD COLUMN expires_at TIMESTAMPTZ,
    ADD COLUMN expired_at TIMESTAMPTZ;

UPDATE exchange_orders
SET expiry_days = 90, expires_at = created_at + INTERVAL '90 days'
WHERE order_type = 'LIMIT';

CREATE INDEX exchange_orders_expiry_idx ON exchange_orders (expires_at, priority)
    WHERE status = 'OPEN' AND reservation_managed;

