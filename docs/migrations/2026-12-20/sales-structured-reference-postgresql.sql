-- Only a newly numbered invoice gets a Belgian structured communication.
-- A NULL reference preserves the instructions on every historical document.
BEGIN;
ALTER TABLE sales_order ADD COLUMN IF NOT EXISTS structured_reference varchar(20);
CREATE UNIQUE INDEX IF NOT EXISTS ux_sales_order_structured_reference
    ON sales_order (structured_reference) WHERE structured_reference IS NOT NULL;
COMMIT;
