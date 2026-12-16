-- SimplePay: the payroll service that does the final tax, payslips and SARS files.

-- Which SimplePay company belongs to which employer
create table simplepay_connection (
    employer_id  uuid primary key references employer (id),
    client_id    bigint      not null unique,
    client_name  text        not null,
    connected_at timestamptz not null
);
-- The server holds one SimplePay key, so only one employer can use it
create unique index one_simplepay_connection on simplepay_connection ((true));

-- Which SimplePay employee is which Mvuzo worker
create table simplepay_worker (
    worker_id     uuid primary key references worker (id),
    employer_id   uuid   not null references simplepay_connection (employer_id) on delete cascade,
    employee_id   bigint not null,
    employee_name text   not null,
    unique (employer_id, employee_id)
);

-- What was sent for each worker's month, and what SimplePay made of it
create table simplepay_slip (
    run_id     uuid        not null references payroll_run (id),
    worker_id  uuid        not null references worker (id),
    payslip_id bigint,
    status     text        not null check (status in ('SENT', 'FAILED')),
    -- Why sending failed, in words the employer can act on
    problem    text,
    sent_at    timestamptz not null,
    -- SimplePay's own figures, filled in once it has worked them out
    gross      numeric(12, 2),
    paye       numeric(12, 2),
    uif        numeric(12, 2),
    net_pay    numeric(12, 2),
    finalised  boolean     not null default false,
    read_at    timestamptz,
    primary key (run_id, worker_id),
    check (status <> 'SENT' or payslip_id is not null),
    check ((status = 'FAILED') = (problem is not null))
);
