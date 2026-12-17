-- One set of reusable carton images per product. This additive migration is rerunnable.
-- The fingerprint matches the label data, dimensions, photo and renderer version.
begin;
set local lock_timeout = '15s';
create table if not exists carton_artwork (
    product_id bigint primary key,
    fingerprint varchar(128) not null,
    box_png bytea not null,
    photo_jpeg bytea,
    sketch_png bytea,
    updated_at timestamp(6) with time zone not null,
    constraint fk_carton_artwork_product foreign key (product_id) references product(id) on delete cascade
);
commit;
