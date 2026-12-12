-- Employer settings
alter table employer add column sdl_liable boolean not null default false;

-- Urgent open shifts that off-duty workers can claim
create table open_shift (
    id          uuid primary key default gen_random_uuid(),
    employer_id uuid           not null references employer (id),
    site_id     uuid           not null references site (id),
    starts_at   timestamptz    not null,
    ends_at     timestamptz    not null,
    bonus       numeric(12, 2) not null default 0 check (bonus >= 0),
    note        text,
    status      text           not null check (status in ('OPEN', 'CLAIMED', 'COMPLETED', 'CANCELLED')),
    claimed_by  uuid references worker (id),
    claimed_at  timestamptz,
    session_id  uuid references work_session (id),
    created_at  timestamptz    not null default now(),
    check (ends_at > starts_at),
    check ((status in ('CLAIMED', 'COMPLETED')) = (claimed_by is not null))
);
create index open_shift_employer on open_shift (employer_id, starts_at desc);
create index open_shift_claimed on open_shift (claimed_by, status);

alter table work_session add column open_shift_id uuid references open_shift (id);

-- Project budgets set aside for milestone pay
create table project (
    id          uuid primary key default gen_random_uuid(),
    employer_id uuid           not null references employer (id),
    name        text           not null,
    budget      numeric(12, 2) not null check (budget > 0),
    status      text           not null check (status in ('ACTIVE', 'CLOSED')),
    created_at  timestamptz    not null default now(),
    closed_at   timestamptz
);

create table milestone (
    id          uuid primary key default gen_random_uuid(),
    project_id  uuid           not null references project (id),
    name        text           not null,
    amount      numeric(12, 2) not null check (amount > 0),
    status      text           not null check (status in ('PENDING', 'RELEASED', 'CANCELLED')),
    created_at  timestamptz    not null default now(),
    released_at timestamptz
);

create table milestone_worker (
    milestone_id uuid not null references milestone (id),
    worker_id    uuid not null references worker (id),
    primary key (milestone_id, worker_id)
);

-- Earnings that are not clocked time: shift bonuses and milestone pay
create table extra_earning (
    id         uuid primary key default gen_random_uuid(),
    worker_id  uuid           not null references worker (id),
    kind       text           not null check (kind in ('SHIFT_BONUS', 'MILESTONE')),
    ref_id     uuid           not null,
    pay_period char(7)        not null,
    gross      numeric(12, 2) not null check (gross > 0),
    paye       numeric(12, 2) not null,
    uif        numeric(12, 2) not null,
    net        numeric(12, 2) not null,
    created_at timestamptz    not null default now(),
    check (net = gross - paye - uif),
    unique (worker_id, kind, ref_id)
);
create index extra_earning_period on extra_earning (worker_id, pay_period);

-- Payouts now come in kinds. ADVANCE and ESSENTIAL count against the advance limit;
-- BOUNTY and MILESTONE pay 100% of specific earnings straight away.
alter table payout add column kind text not null default 'ADVANCE'
    check (kind in ('ADVANCE', 'BOUNTY', 'ESSENTIAL', 'MILESTONE'));
alter table payout add column product text;
alter table payout add column recipient text;
alter table payout add column voucher_code text;
alter table payout add column project_id uuid references project (id);

-- Skills Development Levy, posted when a month is locked
alter table payroll_run add column sdl numeric(12, 2) not null default 0;
