-- Website notices belong to individual SKUs, independent of inventory and sales.
-- Existing rows keep following inventory. Earlier releases ignore the new columns.
begin;
set local lock_timeout = '15s';
set local statement_timeout = '60s';
alter table product
    add column if not exists website_out_of_stock boolean not null default false,
    add column if not exists website_restock_from date,
    add column if not exists website_restock_until date;
commit;
