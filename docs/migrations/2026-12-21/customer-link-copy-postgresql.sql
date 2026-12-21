-- Null for every existing mailed link. Manual copies may be renewed separately.
ALTER TABLE customer_account_token ADD COLUMN IF NOT EXISTS manual_copy boolean;
