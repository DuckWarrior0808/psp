CREATE TABLE session_signing_key (
    singleton BOOLEAN PRIMARY KEY DEFAULT TRUE CHECK (singleton),
    secret BYTEA NOT NULL CHECK (octet_length(secret) = 32)
);

INSERT INTO session_signing_key (secret)
SELECT sha256(convert_to(gen_random_uuid()::text || gen_random_uuid()::text ||
                         gen_random_uuid()::text || gen_random_uuid()::text, 'UTF8'));
