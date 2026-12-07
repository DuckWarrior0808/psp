ALTER TABLE share_balances ADD COLUMN invested_cost NUMERIC NOT NULL DEFAULT 0 CHECK (invested_cost >= 0);

CREATE TEMP TABLE holding_replay (
    account_id UUID NOT NULL,
    instrument_id UUID NOT NULL,
    quantity BIGINT NOT NULL,
    cost NUMERIC NOT NULL DEFAULT 0,
    PRIMARY KEY (account_id, instrument_id)
) ON COMMIT DROP;

INSERT INTO holding_replay (account_id, instrument_id, quantity)
SELECT issuer_id, id, initial_share_quantity FROM instruments;

DO $$
DECLARE
    trade_record RECORD;
BEGIN
    FOR trade_record IN
        SELECT t.instrument_id, t.quantity, t.price, b.trader_id AS buyer, s.trader_id AS seller
        FROM trades t JOIN exchange_orders b ON b.id = t.buy_order_id
                      JOIN exchange_orders s ON s.id = t.sell_order_id
        ORDER BY t.id
    LOOP
        UPDATE holding_replay
        SET cost = CASE WHEN quantity <= trade_record.quantity THEN 0
                        ELSE round(cost * (quantity - trade_record.quantity) / quantity, 16) END,
            quantity = quantity - trade_record.quantity
        WHERE account_id = trade_record.seller AND instrument_id = trade_record.instrument_id;

        INSERT INTO holding_replay (account_id, instrument_id, quantity, cost)
        VALUES (trade_record.buyer, trade_record.instrument_id, trade_record.quantity,
                trade_record.quantity * trade_record.price)
        ON CONFLICT (account_id, instrument_id) DO UPDATE
        SET quantity = holding_replay.quantity + EXCLUDED.quantity,
            cost = holding_replay.cost + EXCLUDED.cost;
    END LOOP;
END $$;

UPDATE share_balances b SET invested_cost = r.cost
FROM holding_replay r
WHERE b.account_id = r.account_id AND b.instrument_id = r.instrument_id;

