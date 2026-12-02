CREATE TABLE instruments (
    id UUID PRIMARY KEY,
    issuer_id UUID NOT NULL REFERENCES accounts (id),
    symbol VARCHAR(12) NOT NULL UNIQUE CHECK (symbol ~ '^[A-Z][A-Z0-9]{0,11}$'),
    company_name VARCHAR(120) NOT NULL CHECK (length(btrim(company_name)) > 0),
    currency VARCHAR(3) NOT NULL CHECK (currency ~ '^[A-Z]{3}$'),
    initial_share_quantity BIGINT NOT NULL CHECK (initial_share_quantity > 0),
    idempotency_key VARCHAR(128),
    UNIQUE (issuer_id, idempotency_key)
);

