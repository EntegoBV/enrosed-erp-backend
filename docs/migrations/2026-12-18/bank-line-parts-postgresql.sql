-- One bank transaction over several costs (2026-12-18): a line may carry several bank-led cost registrations, one per
-- request. The receipt's key moves from the bank line to the request; the line keeps an index. Rerunnable: the key moves
-- only while it is still on the line. No other schema change; rollback: the old key needs one receipt per line again.
begin;
set local lock_timeout = '15s';
set local statement_timeout = '60s';
do $$
declare
    key_name text;
begin
    if to_regclass('bank_cost_registration') is null then
        return;
    end if;
    select c.conname into key_name
    from pg_constraint c
    join pg_attribute a on a.attrelid = c.conrelid and a.attnum = any (c.conkey)
    where c.conrelid = 'bank_cost_registration'::regclass and c.contype = 'p'
      and array_length(c.conkey, 1) = 1 and a.attname = 'bank_statement_line_id';
    if key_name is not null then
        execute format('alter table bank_cost_registration drop constraint %I', key_name);
        alter table bank_cost_registration alter column bank_statement_line_id set not null;
        alter table bank_cost_registration add constraint bank_cost_registration_pkey primary key (request_id);
    end if;
    create index if not exists ix_bank_cost_registration_line on bank_cost_registration (bank_statement_line_id);
end $$;
commit;
