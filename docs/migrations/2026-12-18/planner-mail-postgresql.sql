-- Apps round (2026-12-18): a planner point remembers the mail it came from (PlannerResource.PlannerItem.mailId).
-- Empty on every existing row. Additive and rerunnable; a mail that disappears leaves the point without it.
-- Rollback: the column can stay.
begin;
set local lock_timeout = '15s';
set local statement_timeout = '60s';
alter table planner_item add column if not exists mail_id bigint;
do $$
begin
    if not exists (select 1 from pg_constraint where conname = 'fk_planner_item_mail') then
        alter table planner_item add constraint fk_planner_item_mail
            foreign key (mail_id) references inbox_message(id) on delete set null;
    end if;
end $$;
create index if not exists ix_planner_item_mail on planner_item (mail_id) where mail_id is not null;
commit;
