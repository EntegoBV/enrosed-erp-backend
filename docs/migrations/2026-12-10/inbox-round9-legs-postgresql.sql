-- Inbox, round 9 (legs): a Gmail conversation in which several correspondents wrote can have one inbox_thread
-- row per correspondent. leg: null for a conversation with one correspondent (nearly all), else the chat key of
-- this row's correspondent. peer_email: who a mail is with (its writer, or who it was written to).
-- The unique key (mailbox_id, remote_id) becomes (mailbox_id, remote_id, leg); while leg is null it protects
-- exactly what the old constraint protected. Nothing is refiled here: that is the application's pass, behind
-- INBOX_LEGS_ENABLED and INBOX_LEGS_REFILE.
-- Runs after inbox-round9-fast-postgresql.sql; rerunnable (every statement says "if not exists" / "if exists").
-- Rollback: see docs/operations/gmail-inbox.md (switch off, refile, then the old build).
begin;
set local lock_timeout = '15s';
alter table inbox_thread add column if not exists leg varchar(300);
alter table inbox_message add column if not exists peer_email varchar(254);
alter table inbox_message add column if not exists in_reply_to varchar(998);
create unique index if not exists ux_inbox_thread_remote_leg
    on inbox_thread (mailbox_id, remote_id, coalesce(leg, ''));
alter table inbox_thread drop constraint if exists uk_inbox_thread_remote;
-- The plain index the entity names from now on (the unique one above already serves the look-ups; this one keeps
-- the entity and the database in step, so Hibernate's "update" has nothing to add).
create index if not exists idx_inbox_thread_remote on inbox_thread (mailbox_id, remote_id);
commit;
