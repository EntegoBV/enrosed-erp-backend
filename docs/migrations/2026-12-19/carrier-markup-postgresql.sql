-- No backfill. Historical orders and carriers without a configured schedule keep zero automatic markup.
ALTER TABLE IF EXISTS carrier ADD COLUMN IF NOT EXISTS freight_markup text;
ALTER TABLE IF EXISTS sales_order ADD COLUMN IF NOT EXISTS freight_markup text;
