ALTER TABLE instruments ADD COLUMN initial_price NUMERIC(20, 8) CHECK (initial_price > 0);
