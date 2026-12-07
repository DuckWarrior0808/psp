ALTER TABLE exchange_orders
    ALTER COLUMN quantity TYPE NUMERIC(27,8),
    ALTER COLUMN filled_quantity TYPE NUMERIC(27,8),
    ALTER COLUMN initial_filled_quantity TYPE NUMERIC(27,8);

ALTER TABLE share_balances
    ALTER COLUMN available TYPE NUMERIC(27,8),
    ALTER COLUMN reserved TYPE NUMERIC(27,8);

ALTER TABLE trades ALTER COLUMN quantity TYPE NUMERIC(27,8);
ALTER TABLE stop_orders ALTER COLUMN quantity TYPE NUMERIC(27,8);

