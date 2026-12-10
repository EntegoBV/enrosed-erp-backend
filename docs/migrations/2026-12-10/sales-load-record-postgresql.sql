-- Laadindeling (load record) per sales document (2026-12-10, Emre: "manueel ... aanduiden welke product op welke
-- pallet is terechtgekomen ... daar moeten we de 3D ook kunnen bewaren"): what was really loaded on which pallet or
-- kar, with the 3D placement when it was saved from the 3D. The pakbon prints it before the hand pallets and the
-- automatic layout. A side table on purpose: saving it never changes sales_order (no version, price, freight or
-- pallet count), so it is allowed in every status.
-- sales_load_record.payload: JSON {"units":[{label,type,heightCm,items:[{productId,cartons}],boxes:[...]|null}]},
--   at most 2,000,000 characters (SalesLoadRecords.MAX_PAYLOAD); saved_at the optimistic check the ERP sends back
--   as baseSavedAt; saved_by the staff name.
--
-- Additive and rerunnable: one new table, named as its entity names it (SalesLoadRecordEntity; Hibernate's schema
-- update creates the same); no existing row is touched. The foreign key cascades a hard-deleted order. An older
-- backend never reads or writes the table.
-- Runs after the other 2026-12-10 product scripts (neither depends on the other).
begin;
set local lock_timeout = '15s';

create table if not exists sales_load_record (
    order_id bigint not null,
    payload text not null,
    saved_at timestamp(6) with time zone not null,
    saved_by varchar(200),
    constraint sales_load_record_pkey primary key (order_id),
    constraint fk_sales_load_record_order foreign key (order_id) references sales_order(id) on delete cascade
);

commit;
