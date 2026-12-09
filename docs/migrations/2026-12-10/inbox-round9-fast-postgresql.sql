-- Inbox, round 9 (fast): a pin on a chat, the pixel size of a picture, stored thumbnails, and a rule per sender
-- ("Naar Meldingen" / "Dit is een persoon"). New nullable columns on inbox_chat and inbox_attachment; two new
-- tables. thumb_key is "<attachment id>:<size>" with size s or m (also in thumb_size, not in a column called size);
-- rule is PERSON or NOTICE; thumb_state is NONE when no thumbnail can be made.
-- Runs after inbox-round9-send-postgresql.sql; additive and rerunnable.
-- Rollback: drop table inbox_thumb, inbox_sender_rule; the columns can stay.
begin;
set local lock_timeout = '15s';
alter table inbox_chat add column if not exists pinned_at timestamptz;
alter table inbox_chat add column if not exists pinned_by varchar(100);
alter table inbox_attachment add column if not exists width integer;
alter table inbox_attachment add column if not exists height integer;
alter table inbox_attachment add column if not exists thumb_state varchar(8);
create table if not exists inbox_thumb (
    thumb_key varchar(40) primary key,
    attachment_id bigint not null,
    thumb_size varchar(2) not null,
    width integer not null,
    height integer not null,
    bytes bytea not null,
    created_at timestamptz not null
);
create index if not exists idx_inbox_thumb_attachment on inbox_thumb (attachment_id);
create table if not exists inbox_sender_rule (
    email varchar(254) primary key,
    rule varchar(16) not null,
    created_by varchar(100) not null,
    created_at timestamptz not null
);
commit;
