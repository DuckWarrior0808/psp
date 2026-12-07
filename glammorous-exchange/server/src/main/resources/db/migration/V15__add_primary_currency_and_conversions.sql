ALTER TABLE accounts ADD COLUMN primary_currency VARCHAR(3) NOT NULL DEFAULT 'EUR'
    CHECK (primary_currency IN ('EUR', 'USD'));

CREATE TABLE cash_conversions (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    account_id UUID NOT NULL REFERENCES accounts (id),
    source_currency VARCHAR(3) NOT NULL CHECK (source_currency IN ('EUR', 'USD')),
    target_currency VARCHAR(3) NOT NULL CHECK (target_currency IN ('EUR', 'USD')),
    source_amount NUMERIC NOT NULL CHECK (source_amount > 0),
    target_amount NUMERIC NOT NULL CHECK (target_amount > 0),
    rate NUMERIC NOT NULL CHECK (rate > 0),
    recorded_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CHECK (source_currency <> target_currency)
);

