-- The market simulator links listed instruments to a Coinbase product and moves their price with it.
ALTER TABLE instruments
    ADD COLUMN reference_product VARCHAR(21) CHECK (reference_product ~ '^[A-Z0-9]{2,10}-[A-Z0-9]{2,10}$'),
    ADD COLUMN reference_start_price NUMERIC(30, 12) CHECK (reference_start_price > 0);
