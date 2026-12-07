ALTER TABLE accounts DROP CONSTRAINT accounts_account_type_check;
ALTER TABLE accounts ADD CONSTRAINT accounts_account_type_check
    CHECK (account_type IN ('TRADER', 'COMPANY', 'ADMIN'));

CREATE TABLE listing_requests (
    id UUID PRIMARY KEY,
    issuer_id UUID NOT NULL REFERENCES accounts (id),
    symbol VARCHAR(5) NOT NULL,
    company_name VARCHAR(120) NOT NULL,
    currency VARCHAR(3) NOT NULL,
    share_quantity BIGINT NOT NULL CHECK (share_quantity > 0),
    initial_price NUMERIC(20,8) NOT NULL CHECK (initial_price > 0),
    status VARCHAR(8) NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING','APPROVED','REJECTED')),
    instrument_id UUID REFERENCES instruments (id),
    decided_by UUID REFERENCES accounts (id),
    decided_at TIMESTAMPTZ,
    reason VARCHAR(500),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    idempotency_key VARCHAR(128),
    UNIQUE (issuer_id, idempotency_key)
);

