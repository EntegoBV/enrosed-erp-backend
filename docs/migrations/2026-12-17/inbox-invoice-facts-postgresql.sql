-- Factuur zoeken in mail (2026-12-17): what stands in a mailed PDF (amounts, numbers, IBANs), read once here on the
-- server without AI, so a payment finds its invoice by amount. No file and no running text is kept.
-- Additive and rerunnable; rollback: drop table inbox_invoice_fact (it is read again by itself).
begin;
set local lock_timeout = '15s';
set local statement_timeout = '60s';
create table if not exists inbox_invoice_fact (
    attachment_id bigint primary key,
    status varchar(12) not null,
    amounts varchar(4000),
    numbers varchar(4000),
    ibans varchar(600),
    vat_numbers varchar(300),
    total_amount numeric(19,2),
    read_at timestamp(6) with time zone not null,
    constraint fk_inbox_invoice_fact_attachment foreign key (attachment_id) references inbox_attachment(id) on delete cascade
);
commit;
