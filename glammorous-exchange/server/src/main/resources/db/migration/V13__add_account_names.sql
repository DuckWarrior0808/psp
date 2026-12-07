ALTER TABLE accounts ADD COLUMN display_name VARCHAR(120);
UPDATE accounts SET display_name = left(split_part(email, '@', 1), 120);
ALTER TABLE accounts ALTER COLUMN display_name SET NOT NULL;
ALTER TABLE accounts ADD CONSTRAINT accounts_display_name_check CHECK (length(btrim(display_name)) > 0);
