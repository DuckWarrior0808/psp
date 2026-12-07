CREATE TABLE share_balances (
    account_id UUID NOT NULL REFERENCES accounts (id),
    instrument_id UUID NOT NULL REFERENCES instruments (id),
    available BIGINT NOT NULL DEFAULT 0 CHECK (available >= 0),
    reserved BIGINT NOT NULL DEFAULT 0 CHECK (reserved >= 0),
    PRIMARY KEY (account_id, instrument_id)
);

INSERT INTO share_balances (account_id, instrument_id, available)
SELECT issuer_id, id, initial_share_quantity FROM instruments;

