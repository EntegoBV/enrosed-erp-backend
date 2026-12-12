BEGIN;
ALTER TABLE product_tica_location_price ADD COLUMN IF NOT EXISTS stock_location_id bigint;
DO $$
BEGIN
    IF NOT EXISTS (SELECT FROM pg_constraint WHERE conrelid = 'product_tica_location_price'::regclass
                   AND conname = 'fk_tica_location_price_point') THEN
        ALTER TABLE product_tica_location_price ADD CONSTRAINT fk_tica_location_price_point
            FOREIGN KEY (stock_location_id) REFERENCES stock_location(id);
    END IF;
    IF EXISTS (SELECT FROM information_schema.columns WHERE table_schema = current_schema()
               AND table_name = 'product_tica_location_price' AND column_name = 'location_name'
               AND character_maximum_length < 255) THEN
        ALTER TABLE product_tica_location_price ALTER COLUMN location_name TYPE varchar(255);
    END IF;
END $$;
CREATE INDEX IF NOT EXISTS idx_tica_location_price_point
    ON product_tica_location_price(product_id, stock_location_id, id);
COMMIT;
