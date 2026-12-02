CREATE TABLE accounts (
    id UUID PRIMARY KEY,
    email TEXT NOT NULL,
    password_hash TEXT NOT NULL CHECK (length(password_hash) > 0),
    account_type TEXT NOT NULL CHECK (account_type IN ('TRADER', 'COMPANY')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CHECK (email = btrim(email) AND length(email) BETWEEN 1 AND 254)
);

CREATE UNIQUE INDEX accounts_email_unique ON accounts (lower(email));

