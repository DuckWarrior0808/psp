ALTER TABLE instruments ADD COLUMN book_revision BIGINT NOT NULL DEFAULT 0 CHECK (book_revision >= 0);

CREATE TABLE exchange_orders (
    id UUID PRIMARY KEY,
    priority BIGINT GENERATED ALWAYS AS IDENTITY UNIQUE,
    instrument_id UUID NOT NULL REFERENCES instruments (id),
    trader_id UUID NOT NULL REFERENCES accounts (id),
    side VARCHAR(4) NOT NULL CHECK (side IN ('BUY', 'SELL')),
    order_type VARCHAR(6) NOT NULL CHECK (order_type IN ('MARKET', 'LIMIT')),
    quantity BIGINT NOT NULL CHECK (quantity > 0),
    filled_quantity BIGINT NOT NULL DEFAULT 0 CHECK (filled_quantity BETWEEN 0 AND quantity),
    limit_price NUMERIC(20, 8),
    status VARCHAR(9) NOT NULL CHECK (status IN ('OPEN', 'FILLED', 'CANCELLED')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CHECK ((order_type = 'LIMIT' AND limit_price IS NOT NULL AND limit_price > 0)
           OR (order_type = 'MARKET' AND limit_price IS NULL)),
    CHECK ((status = 'FILLED' AND filled_quantity = quantity)
           OR (status IN ('OPEN', 'CANCELLED') AND filled_quantity < quantity)),
    CHECK (status <> 'OPEN' OR order_type = 'LIMIT')
);

CREATE INDEX exchange_orders_book_idx
    ON exchange_orders (instrument_id, side, limit_price, priority)
    WHERE status = 'OPEN';

CREATE FUNCTION advance_order_book_revision() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        IF NEW.status = 'OPEN' THEN
            UPDATE instruments SET book_revision = book_revision + 1 WHERE id = NEW.instrument_id;
        END IF;
    ELSIF TG_OP = 'DELETE' THEN
        IF OLD.status = 'OPEN' THEN
            UPDATE instruments SET book_revision = book_revision + 1 WHERE id = OLD.instrument_id;
        END IF;
    ELSE
        IF OLD.instrument_id <> NEW.instrument_id THEN
            RAISE EXCEPTION 'An order cannot change instruments';
        END IF;
        IF (OLD.status = 'OPEN' OR NEW.status = 'OPEN')
                AND (OLD.status, OLD.side, OLD.limit_price, OLD.quantity, OLD.filled_quantity)
                    IS DISTINCT FROM
                    (NEW.status, NEW.side, NEW.limit_price, NEW.quantity, NEW.filled_quantity) THEN
            UPDATE instruments SET book_revision = book_revision + 1 WHERE id = NEW.instrument_id;
        END IF;
    END IF;
    RETURN NULL;
END;
$$;

CREATE TRIGGER exchange_orders_book_revision
    AFTER INSERT OR UPDATE OR DELETE ON exchange_orders
    FOR EACH ROW EXECUTE FUNCTION advance_order_book_revision();

