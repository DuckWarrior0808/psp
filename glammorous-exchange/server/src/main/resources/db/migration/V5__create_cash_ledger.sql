CREATE TABLE cash_balances (
    account_id UUID NOT NULL REFERENCES accounts (id),
    currency VARCHAR(3) NOT NULL CHECK (currency ~ '^[A-Z]{3}$'),
    available NUMERIC NOT NULL DEFAULT 0 CHECK (available >= 0),
    reserved NUMERIC NOT NULL DEFAULT 0 CHECK (reserved >= 0),
    PRIMARY KEY (account_id, currency)
);

CREATE TABLE cash_transfers (
    id UUID PRIMARY KEY,
    account_id UUID NOT NULL REFERENCES accounts (id),
    currency VARCHAR(3) NOT NULL CHECK (currency ~ '^[A-Z]{3}$'),
    direction VARCHAR(10) NOT NULL CHECK (direction IN ('DEPOSIT', 'WITHDRAWAL')),
    amount NUMERIC(20, 8) NOT NULL CHECK (amount > 0),
    idempotency_key VARCHAR(128),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    FOREIGN KEY (account_id, currency) REFERENCES cash_balances (account_id, currency),
    UNIQUE (account_id, idempotency_key)
);

