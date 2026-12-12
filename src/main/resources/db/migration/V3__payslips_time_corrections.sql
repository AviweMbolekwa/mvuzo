-- Payslips must show the employer's address and the worker's occupation (BCEA section 33)
alter table employer add column address text not null default '';
alter table worker add column occupation text not null default 'General worker';

-- A worker asks the manager to fix their time: a clock-out they forgot, or a shift they couldn't clock in for
create table time_correction (
    id            uuid primary key default gen_random_uuid(),
    employer_id   uuid        not null references employer (id),
    worker_id     uuid        not null references worker (id),
    kind          text        not null check (kind in ('FORGOT_OUT', 'MISSED_SHIFT')),
    site_id       uuid        not null references site (id),
    -- FORGOT_OUT: the session left open. MISSED_SHIFT: the session created when it's approved.
    session_id    uuid references work_session (id),
    started_at    timestamptz not null,
    ended_at      timestamptz not null,
    pay_period    char(7)     not null,
    note          text        not null check (length(trim(note)) > 0),
    status        text        not null default 'PENDING'
                  check (status in ('PENDING', 'APPROVED', 'REJECTED', 'CANCELLED')),
    decision_note text,
    created_at    timestamptz not null,
    decided_at    timestamptz,
    check (ended_at > started_at),
    check ((status = 'PENDING') = (decided_at is null)),
    check (kind <> 'FORGOT_OUT' or session_id is not null),
    check (status <> 'REJECTED' or length(trim(coalesce(decision_note, ''))) > 0)
);
create unique index one_pending_fix_per_session on time_correction (session_id)
    where status = 'PENDING' and kind = 'FORGOT_OUT';
create index time_correction_by_employer on time_correction (employer_id, status, created_at);
create index time_correction_by_worker on time_correction (worker_id, created_at);

-- A session can now start or end through an approved correction instead of a GPS clock event
alter table work_session alter column clock_in_id drop not null;
alter table work_session add column correction_id uuid references time_correction (id);

do $$
declare c text;
begin
    select conname into c from pg_constraint
    where conrelid = 'work_session'::regclass and contype = 'c'
      and pg_get_constraintdef(oid) like '%(ended_at IS NULL) = (clock_out_id IS NULL)%';
    execute format('alter table work_session drop constraint %I', c);
end $$;

alter table work_session add constraint session_out_event_needs_end
    check (clock_out_id is null or ended_at is not null);
alter table work_session add constraint session_started_by_event_or_fix
    check (clock_in_id is not null or correction_id is not null);
alter table work_session add constraint session_ended_by_event_or_fix
    check (ended_at is null or clock_out_id is not null or correction_id is not null);
