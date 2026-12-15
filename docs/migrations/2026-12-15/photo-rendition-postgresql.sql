-- Stored small copies of photos for the ERP's own screens (PhotoRenditionEntity, 2026-12-15): a grid after a restart
-- reads one row per photo instead of decoding the original. rendition_key is "<policy>:<source storage key>";
-- same_as_source rows keep no bytes (the original is served). Deleting a photo blob deletes its copies.
-- Additive and rerunnable. Rollback: drop table photo_rendition (the copies are made again on the first view).
begin;
set local lock_timeout = '15s';
create table if not exists photo_rendition (
    rendition_key varchar(120) primary key,
    source_key varchar(80) not null,
    source_size bigint not null,
    filename varchar(255),
    content_type varchar(100) not null,
    sha256 varchar(64) not null,
    width_px integer not null,
    height_px integer not null,
    size_bytes bigint not null,
    resized boolean not null,
    reuse_reason varchar(24),
    same_as_source boolean not null,
    bytes bytea,
    created_at timestamptz not null
);
create index if not exists idx_photo_rendition_source on photo_rendition (source_key);
commit;
