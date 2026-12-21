-- Optional lookup key for a company name and VAT number independently confirmed in VIES.
-- Existing reports and original request fingerprints stay untouched.
BEGIN;
ALTER TABLE company_research_run ADD COLUMN IF NOT EXISTS confirmed_key varchar(64);
CREATE INDEX IF NOT EXISTS idx_research_confirmed ON company_research_run (confirmed_key, started_at);
COMMIT;
