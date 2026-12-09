-- Inbox, round 9 (clean): one mail, only the writer's words. New nullable columns on inbox_message and
-- inbox_thread; one partial index. No existing row is changed here (the backfill is the application's, behind
-- INBOX_CLEAN_BACKFILL). Rollback: the columns can stay; the backend of before ignores them.
--
-- inbox_message: in_reply_to (the In-Reply-To header as received), own_text / signature_text / footer_text (the
--   writer's own words, the signature block and the legal footer taken off them), chain_json (the earlier mails the
--   mail carries, with what each was matched to), chain_state (NONE, SPLIT, INTERLEAVED or WHOLE), chain_v (the
--   cleaner's version that wrote the row), chain_at, chain_loose (an earlier mail that is in no mailbox here),
--   own_rich (the own part does not survive as text: a table, pictures, buttons).
-- inbox_thread: preview / preview_kind (the row's words and their kind: TEXT, SUMMARY, FILES, SUBJECT, EMPTY).
-- Codes are plain varchar without a CHECK constraint, like the other inbox codes.
-- Runs after inbox-round7-postgresql.sql; additive and rerunnable.
begin;
set local lock_timeout = '15s';
alter table inbox_message add column if not exists in_reply_to varchar(998);
alter table inbox_message add column if not exists own_text text;
alter table inbox_message add column if not exists signature_text text;
alter table inbox_message add column if not exists footer_text text;
alter table inbox_message add column if not exists chain_json text;
alter table inbox_message add column if not exists chain_state varchar(16);
alter table inbox_message add column if not exists chain_v integer;
alter table inbox_message add column if not exists chain_at timestamptz;
alter table inbox_message add column if not exists chain_loose boolean;
alter table inbox_message add column if not exists own_rich boolean;
alter table inbox_thread add column if not exists preview varchar(240);
alter table inbox_thread add column if not exists preview_kind varchar(8);
-- Partial on purpose: a Message-ID is 998 characters at most and need not be ASCII; an index row has a size
-- limit, and a mail must never fail to store because of an index. Look-ups repeat the length condition.
create index if not exists idx_inbox_message_rfc on inbox_message (rfc_message_id)
    where length(rfc_message_id) <= 400;
commit;
