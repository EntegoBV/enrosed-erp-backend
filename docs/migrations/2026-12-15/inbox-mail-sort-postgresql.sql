-- Inbox, categories: each incoming mail is sorted once by MailSort (Betalingen, Verkoopkansen, TICA, ESTA, Container).
-- inbox_message: sort_v (MailSort.VERSION that wrote the row; null = not sorted yet), sort_body (sorted with the body,
--   so with the file names), topics (" esta containers ", "" for none), ask (0, 1 words of a buyer, 2 asks to buy),
--   bill (0, 1 asks for money, 2 carries the invoice), bill_key (what makes mails one bill: "<sender domain>#<number>",
--   else the Message-ID's digest), bill_ref / bill_amount (as written in the mail), bill_reminder.
-- inbox_thread: topics of its mails, ask_at / ask_message_id: its newest mail of a buyer.
-- inbox_bill: "Afgehandeld" for one bill, for the whole team. A table of its own: the columns above are derived and
--   written again by a later version of the rules, what a person decided never is.
-- Nothing is filled in here: MailSortPass sorts the stored mail after the start, newest first.
-- Runs after inbox-unsubscribe-postgresql.sql; additive and rerunnable.
-- Rollback: the columns and the table can stay; an older build does not read them.
begin;
set local lock_timeout = '15s';
alter table inbox_message add column if not exists sort_v integer;
alter table inbox_message add column if not exists sort_body boolean;
alter table inbox_message add column if not exists topics varchar(60);
alter table inbox_message add column if not exists ask integer;
alter table inbox_message add column if not exists bill integer;
alter table inbox_message add column if not exists bill_key varchar(160);
alter table inbox_message add column if not exists bill_ref varchar(40);
alter table inbox_message add column if not exists bill_amount varchar(32);
alter table inbox_message add column if not exists bill_reminder boolean;
alter table inbox_thread add column if not exists topics varchar(60);
alter table inbox_thread add column if not exists ask_at timestamptz;
alter table inbox_thread add column if not exists ask_message_id bigint;
create table if not exists inbox_bill (
    bill_key varchar(160) primary key,
    done_at timestamptz,
    done_by varchar(100),
    updated_at timestamptz not null
);
create index if not exists idx_inbox_message_bill on inbox_message (sent_at desc) where bill_key is not null;
create index if not exists idx_inbox_message_unsorted on inbox_message (sent_at desc) where sort_v is null and direction = 'IN';
commit;
