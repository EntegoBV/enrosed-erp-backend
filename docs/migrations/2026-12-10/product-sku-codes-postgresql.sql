-- Reserve source codes across product renames, including concurrent SQL writers.
begin;
lock table product in share row exclusive mode;
create table if not exists product_sku_code (
    sku varchar(255) collate "C" primary key,
    product_id bigint references product(id) on delete set null
);
create index if not exists product_sku_code_product_idx on product_sku_code(product_id);
insert into product_sku_code(sku, product_id)
    select sku, id from product where sku is not null and btrim(sku) <> ''
    on conflict (sku) do nothing;
do $$
begin
    if exists (select 1 from product p join product_sku_code c on c.sku = p.sku
               where c.product_id is distinct from p.id) then
        raise exception 'Conflicting product SKU ownership before installing reservation trigger';
    end if;
end $$;

create or replace function reserve_product_sku() returns trigger language plpgsql as $$
begin
    if tg_op = 'UPDATE' and new.sku is not distinct from old.sku then return new; end if;
    if new.sku is null or btrim(new.sku) = '' then return new; end if;
    insert into product_sku_code(sku, product_id) values (new.sku, new.id)
    on conflict (sku) do update set product_id = excluded.product_id
        where product_sku_code.product_id = excluded.product_id;
    if not found then
        raise exception 'SKU % is reserved for another article', new.sku using errcode = '23505';
    end if;
    return new;
end $$;
create or replace trigger product_reserve_sku after insert or update of sku on product
    for each row execute function reserve_product_sku();
commit;
