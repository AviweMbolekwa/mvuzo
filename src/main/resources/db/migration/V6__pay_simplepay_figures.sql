-- When SimplePay does the final payroll, its figures are the ones that get paid.

-- Whose figures this month was paid on, and the employer's UIF when SimplePay worked it out
alter table payroll_run add column settled_by text not null default 'MVUZO' check (settled_by in ('MVUZO', 'SIMPLEPAY'));
alter table payroll_run add column employer_uif numeric(12, 2);

-- Deductions only SimplePay knows about, such as medical aid or a garnishee order
alter table payroll_line add column other_deductions numeric(12, 2) not null default 0;

-- The rest of what's on SimplePay's payslip
alter table simplepay_slip add column early_pay numeric(12, 2);
alter table simplepay_slip add column employer_uif numeric(12, 2);
alter table simplepay_slip add column sdl numeric(12, 2);
alter table simplepay_slip add column employer_other numeric(12, 2);
-- Mvuzo's own figures, kept for comparison once the payroll line holds SimplePay's
alter table simplepay_slip add column counted_gross numeric(12, 2);
alter table simplepay_slip add column counted_paye numeric(12, 2);
alter table simplepay_slip add column counted_uif numeric(12, 2);
alter table simplepay_slip add column counted_net numeric(12, 2);
