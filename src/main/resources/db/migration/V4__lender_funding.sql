-- Lenders: registered credit providers who fund early pay. Mvuzo never holds their money.
create table lender (
    id            uuid primary key default gen_random_uuid(),
    name          text        not null,
    -- The registration number from the National Credit Regulator, checked by Mvuzo staff before anything is funded
    ncr_number    text        not null unique,
    contact_email text        not null,
    api_key_hash  text        not null unique,
    status        text        not null default 'PENDING' check (status in ('PENDING', 'VERIFIED', 'SUSPENDED')),
    created_at    timestamptz not null,
    verified_at   timestamptz,
    check (status <> 'VERIFIED' or verified_at is not null)
);

-- The employer agreed to show verified lenders its payroll totals (never worker names)
alter table employer add column seeking_funding boolean not null default false;

-- A lender's offer to one employer. Once accepted it is the agreement that early pay is funded under.
create table facility (
    id               uuid primary key default gen_random_uuid(),
    employer_id      uuid           not null references employer (id),
    lender_id        uuid           not null references lender (id),
    status           text           not null check (status in ('OFFERED', 'ACTIVE', 'DECLINED', 'WITHDRAWN', 'ENDED')),
    -- The most the employer may owe this lender at one time, fees included
    credit_limit     numeric(12, 2) not null check (credit_limit > 0),
    fee              numeric(12, 2) not null check (fee >= 0),
    -- Each month's early pay is repaid by this day of the next month
    repay_day        integer        not null check (repay_day between 1 and 28),
    paused_by_lender boolean        not null default false,
    created_at       timestamptz    not null,
    accepted_at      timestamptz,
    ended_at         timestamptz,
    check (status not in ('ACTIVE', 'ENDED') or accepted_at is not null),
    check ((status = 'ENDED') = (ended_at is not null))
);
-- One lender at a time per employer, and one open offer at a time from each lender
create unique index one_active_facility_per_employer on facility (employer_id) where status = 'ACTIVE';
create unique index one_open_offer_per_lender on facility (employer_id, lender_id) where status = 'OFFERED';
create index facility_by_lender on facility (lender_id, status);

-- Which agreement funded a payout (empty = the employer's own money)
alter table payout add column facility_id uuid references facility (id);
create index payout_facility on payout (facility_id, pay_period) where facility_id is not null;
-- Only ordinary early pay is lender-funded; shifts paid in full, milestones and essentials stay with the employer
alter table payout add constraint only_advances_are_lender_funded check (facility_id is null or kind = 'ADVANCE');

-- The employer paying a lender back for one month of early pay
create table repayment (
    id             uuid primary key default gen_random_uuid(),
    facility_id    uuid           not null references facility (id),
    pay_period     char(7)        not null,
    amount         numeric(12, 2) not null check (amount > 0),
    status         text           not null check (status in ('PENDING', 'SETTLED', 'FAILED')),
    provider_ref   text unique,
    failure_reason text,
    created_at     timestamptz    not null,
    settled_at     timestamptz,
    check ((status = 'SETTLED') = (settled_at is not null))
);
-- A month can't be repaid twice. A failed repayment can be tried again.
create unique index one_live_repayment_per_month on repayment (facility_id, pay_period)
    where status in ('PENDING', 'SETTLED');
