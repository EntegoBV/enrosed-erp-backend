-- Bank matching with Claude (2026-12-08): what Claude answered for one open bank line, so every screen shows the same
-- suggestion and a line is asked once. No money, no link, no foreign key; the bank text itself is not stored.
create table if not exists bank_ai_match (
    bank_statement_line_id bigint primary key,
    line_fingerprint varchar(64) not null,   -- sha-256 of amount|booked_at|account|reference|counterparty
    candidate_keys varchar(2000) not null,   -- comma-separated, in the order sent
    pick_key varchar(80),
    confidence varchar(8),
    pick_signal varchar(12),
    outcome varchar(12) not null,
    model varchar(60) not null,
    input_tokens integer,
    output_tokens integer,
    asked_at timestamptz not null,
    asked_by varchar(100) not null,
    dismissed_at timestamptz,
    dismissed_by varchar(100),
    constraint bank_ai_match_outcome check (outcome in ('PICKED', 'NONE', 'REFUSED'))
);
