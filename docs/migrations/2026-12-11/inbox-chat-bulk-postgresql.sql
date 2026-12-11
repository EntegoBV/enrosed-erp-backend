-- Inbox, UX round 3 (chats selected and moved to Gmail's Trash or Spam, ChatBulk): a conversation moved from the chats
-- keeps its row and its mails, marked here, so "Ongedaan maken" brings back exactly what was there and the lists leave
-- it out. removed_as is TRASH or SPAM (null: shown, every row today); removed_by the staff user; removed_batch the bulk
-- call that set it. Four new nullable columns on inbox_thread; nothing is filled in.
-- Runs after inbox-round9-legs-postgresql.sql; additive and rerunnable.
-- Rollback: the columns can stay. An older build does not read them: it lists the conversations moved to Trash or
-- Spam again (their mails stay in Gmail's Trash or Spam) until its sync removes them at their next change in Gmail.
begin;
set local lock_timeout = '15s';
alter table inbox_thread add column if not exists removed_as varchar(8);
alter table inbox_thread add column if not exists removed_at timestamptz;
alter table inbox_thread add column if not exists removed_by varchar(100);
alter table inbox_thread add column if not exists removed_batch varchar(32);
commit;
