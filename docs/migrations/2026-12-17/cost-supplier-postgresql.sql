-- Kosten & bank (2026-12-17): a cost may name its supplier of Leveranciers, and the reference its invoice asks for on
-- the transfer. Both empty on every existing row. Additive and rerunnable; rollback: the columns can stay.
begin;
set local lock_timeout = '15s';
set local statement_timeout = '60s';
alter table company_cost add column if not exists supplier_id bigint;
alter table company_cost add column if not exists payment_reference varchar(140);
do $$
begin
    if not exists (select 1 from pg_constraint where conname = 'fk_company_cost_supplier') then
        alter table company_cost add constraint fk_company_cost_supplier
            foreign key (supplier_id) references supplier(id) on delete set null;
    end if;
end $$;
create index if not exists ix_company_cost_supplier on company_cost (supplier_id) where supplier_id is not null;
commit;
