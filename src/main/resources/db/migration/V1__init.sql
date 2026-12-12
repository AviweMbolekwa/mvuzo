-- Employers, their sites (geofences) and workers
create table employer (
    id                uuid primary key default gen_random_uuid(),
    name              text          not null,
    api_key_hash      text          not null unique,
    advance_limit_pct numeric(5, 4) not null default 0.5000 check (advance_limit_pct between 0 and 1),
    payout_fee        numeric(12, 2) not null default 0 check (payout_fee >= 0),
    min_payout        numeric(12, 2) not null default 50 check (min_payout > 0),
    created_at        timestamptz   not null default now()
);

create table site (
    id          uuid primary key default gen_random_uuid(),
    employer_id uuid             not null references employer (id),
    name        text             not null,
    lat         double precision not null check (lat between -90 and 90),
    lng         double precision not null check (lng between -180 and 180),
    radius_m    integer          not null check (radius_m between 20 and 2000)
);

create table worker (
    id                     uuid primary key default gen_random_uuid(),
    employer_id            uuid          not null references employer (id),
    full_name              text          not null,
    token_hash             text          not null unique,
    hourly_rate            numeric(12, 2) not null check (hourly_rate > 0),
    expected_monthly_hours numeric(6, 2) not null default 160 check (expected_monthly_hours > 0),
    date_of_birth          date          not null,
    bank_name              text          not null,
    account_last4          text          not null check (account_last4 ~ '^[0-9]{4}$'),
    active                 boolean       not null default true,
    created_at             timestamptz   not null default now()
);
create index worker_employer on worker (employer_id);

-- Every clock attempt is kept, including rejected ones, so managers can see fraud attempts
create table clock_event (
    id            uuid primary key default gen_random_uuid(),
    worker_id     uuid             not null references worker (id),
    site_id       uuid             not null references site (id),
    kind          text             not null check (kind in ('IN', 'OUT')),
    occurred_at   timestamptz      not null,
    lat           double precision not null,
    lng           double precision not null,
    accuracy_m    double precision not null,
    distance_m    double precision not null,
    selfie_sha256 text             not null,
    accepted      boolean          not null,
    reject_reason text,
    check (accepted = (reject_reason is null))
);
create index clock_event_worker on clock_event (worker_id, occurred_at desc);
create index clock_event_selfie on clock_event (worker_id, selfie_sha256);

create table work_session (
    id           uuid primary key default gen_random_uuid(),
    worker_id    uuid        not null references worker (id),
    site_id      uuid        not null references site (id),
    clock_in_id  uuid        not null references clock_event (id),
    clock_out_id uuid references clock_event (id),
    started_at   timestamptz not null,
    ended_at     timestamptz,
    minutes      integer,
    pay_period   char(7),
    gross        numeric(12, 2),
    paye         numeric(12, 2),
    uif          numeric(12, 2),
    net          numeric(12, 2),
    check ((ended_at is null) = (clock_out_id is null)),
    check (ended_at is null or (minutes is not null and pay_period is not null and gross is not null
        and paye is not null and uif is not null and net is not null and net = gross - paye - uif))
);
create unique index one_open_session_per_worker on work_session (worker_id) where ended_at is null;
create index work_session_period on work_session (worker_id, pay_period);

-- Double-entry ledger. Amounts: positive = debit, negative = credit. Every journal sums to zero.
create table ledger_account (
    code text primary key,
    kind text not null check (kind in ('ASSET', 'LIABILITY', 'EXPENSE', 'INCOME'))
);

create table journal (
    id         uuid primary key default gen_random_uuid(),
    kind       text        not null,
    ref_id     uuid        not null,
    memo       text        not null,
    created_at timestamptz not null default now()
);
create index journal_ref on journal (ref_id);

create table posting (
    id           bigserial primary key,
    journal_id   uuid           not null references journal (id),
    account_code text           not null references ledger_account (code),
    amount       numeric(14, 2) not null check (amount <> 0)
);
create index posting_account on posting (account_code);
create index posting_journal on posting (journal_id);

create function check_journal_balanced() returns trigger
    language plpgsql as
$$
declare
    total numeric;
    legs  integer;
begin
    select coalesce(sum(amount), 0), count(*) into total, legs from posting where journal_id = new.journal_id;
    if total <> 0 then
        raise exception 'journal % does not balance (out by %)', new.journal_id, total;
    end if;
    if legs < 2 then
        raise exception 'journal % needs at least two postings', new.journal_id;
    end if;
    return null;
end
$$;

-- Checked at commit, after all legs of a journal are in
create constraint trigger posting_balanced
    after insert on posting
    deferrable initially deferred
    for each row execute function check_journal_balanced();

create function forbid_change() returns trigger
    language plpgsql as
$$
begin
    raise exception '% is append-only: post a reversing journal instead', tg_table_name;
end
$$;

create trigger posting_append_only before update or delete on posting
    for each row execute function forbid_change();
create trigger journal_append_only before update or delete on journal
    for each row execute function forbid_change();

-- Early wage payouts
create table payout (
    id              uuid primary key default gen_random_uuid(),
    worker_id       uuid           not null references worker (id),
    idempotency_key text           not null,
    pay_period      char(7)        not null,
    amount          numeric(12, 2) not null check (amount > 0),
    fee             numeric(12, 2) not null check (fee >= 0),
    status          text           not null check (status in ('PENDING', 'SETTLED', 'FAILED')),
    provider_ref    text unique,
    failure_reason  text,
    created_at      timestamptz    not null default now(),
    settled_at      timestamptz,
    unique (worker_id, idempotency_key)
);
create index payout_period on payout (worker_id, pay_period);

-- Month-end payroll
create table payroll_run (
    id          uuid primary key default gen_random_uuid(),
    employer_id uuid        not null references employer (id),
    pay_period  char(7)     not null,
    status      text        not null check (status in ('LOCKED', 'APPROVED')),
    locked_at   timestamptz not null default now(),
    approved_at timestamptz,
    unique (employer_id, pay_period)
);

create table payroll_line (
    run_id          uuid           not null references payroll_run (id),
    worker_id       uuid           not null references worker (id),
    minutes         integer        not null,
    gross           numeric(12, 2) not null,
    paye_estimated  numeric(12, 2) not null,
    paye_final      numeric(12, 2) not null,
    paye_adjustment numeric(12, 2) not null,
    uif             numeric(12, 2) not null,
    net_accrued     numeric(12, 2) not null,
    advances        numeric(12, 2) not null,
    fees            numeric(12, 2) not null,
    net_due         numeric(12, 2) not null,
    primary key (run_id, worker_id)
);
