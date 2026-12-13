-- Normal sync supplies the header. No provider requests or historical backfill.
-- Safe to rerun. Older releases ignore this nullable column.
begin;
set local lock_timeout = '15s';
alter table inbox_message add column if not exists unsubscribe_url text;
commit;
