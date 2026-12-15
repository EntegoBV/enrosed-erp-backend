-- Staff-only display values. An empty table means the guide is off.
CREATE TABLE IF NOT EXISTS sales_stock_guide (
    id bigint PRIMARY KEY,
    revision bigint NOT NULL,
    enabled boolean NOT NULL,
    quantities text NOT NULL
);
