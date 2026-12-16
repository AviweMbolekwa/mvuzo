# Mvuzo

Workers clock in at the job site with GPS and a selfie. Each verified shift becomes net pay in a double-entry ledger straight away, and workers can take part of what they've already earned before payday. At month end the employer locks payroll, PAYE is recalculated on actual earnings, and one approval settles everyone's salary and produces the bank payment file.

*Umvuzo* is isiXhosa and isiZulu for wages or reward.

It also covers the money that doesn't wait for payday:

- **Open shifts.** A manager posts an urgent shift with a bonus. Off-duty workers see it in the app, the first to tap it gets it, and the shift plus bonus is paid in full the moment they clock out.
- **Essentials with no fee.** Airtime, data, prepaid electricity or a grocery voucher, bought from wages already earned.
- **Lender funding.** Early pay comes from the employer's account, or from a registered credit provider the employer has an agreement with. The lender pays the worker, and the employer pays the lender back on payday. Mvuzo never holds the money.
- **Project budgets.** The employer sets a budget aside for a job. When a manager verifies a milestone, the workers on it are paid their share straight away.

And the two things workers ask about most:

- **Payslips.** Each closed month gives every worker a payslip in the app, which they can save or print. It shows what section 33 of the Basic Conditions of Employment Act asks for: employer name and address, the worker's name and occupation, the period, pay, each deduction and what it's for, what was actually paid, the rate and the hours.
- **Fixing missed time.** "I forgot to clock out" or "I worked but couldn't clock in" goes to the manager with the worker's reason. Nothing is paid until the manager approves it, and an approved fix is paid through the same code as a normal clock-out.

The repo holds the engine (Java 21, Spring Boot 3, PostgreSQL), a worker phone app and an employer dashboard. Payouts and vouchers are simulated, so no real money moves.

## Run it

```bash
./run.sh
```

Then open http://localhost:8080 for the employer dashboard. The first start downloads PostgreSQL 16 into the project and loads a demo company: five workers, last month's and this month's shifts, last month's payroll closed and paid (so every worker has a payslip), early payouts, one rejected clock-in, a time fix waiting for the manager, two open shifts and a project with one milestone paid. The employer key and each worker's app link are written to `data/demo-credentials.txt`.

The worker app is at http://localhost:8080/app/. Phones only allow GPS and the camera over HTTPS, so to use a real phone on the same Wi-Fi:

```bash
./run.sh --lan   # adds https://<your computer's IP>:8443 with a self-signed certificate
```

The lender's page is at http://localhost:8080/lender.html (the demo lender's link is in the same credentials file). New lenders are checked at http://localhost:8080/staff.html with the key in `data/staff-key.txt`.

In the demo, the app also offers "pretend I'm at the site" and a placeholder photo, so it can be tried at a desk.

Needs Java 21 and Maven. No Docker or database install.

```bash
mvn test   # 41 tests, against a real PostgreSQL
```

## The public demo

The live copy runs the `public-demo` profile. "Try the demo" gives each visitor their own made-up company, so nobody sees anyone else's. One company is kept built ahead of time so it opens straight away. Visitors are limited to a few demos an hour and the site to a set number a day. Selfies are checked but never stored. At 03:00 South African time every demo company is wiped (TRUNCATE; the ledger still refuses any UPDATE or DELETE during the day).

To run your own: create a free Postgres database on [Neon](https://neon.com), then on [Render](https://render.com) choose New → Blueprint and pick this repository. `render.yaml` sets up a free Docker web service; paste Neon's connection string as `DATABASE_URL` when asked.

## How the money moves

Every action posts a journal to an append-only ledger. Debits are positive, credits negative, and every journal sums to zero.

| Event | Debit | Credit |
|---|---|---|
| Shift verified at clock-out | Wages expense (gross) · UIF expense (employer's 1%) | Worker's wages payable (net) · PAYE payable · UIF payable (both halves) |
| Worker takes an early payout | Worker's wages payable (amount + fee) | Payout clearing · Fee income |
| Bank confirms the payout | Payout clearing | Employer bank |
| Same two steps, funded by a lender | Worker's wages payable (amount + fee), then Payout clearing | Payout clearing · Owed to lender (fee), then Owed to lender (amount) |
| Employer repays the lender | Owed to lender | Employer bank |
| Bank rejects the payout | Payout clearing · Fee income | Worker's wages payable (a reversal) |
| Month locked | PAYE difference between estimate and final, either way |  |
| Payroll approved | Worker's wages payable (what's left) | Employer bank |
| Open-shift bonus or milestone earned | Wages expense · UIF expense | Worker's wages payable · PAYE payable · UIF payable |
| Essentials bought | Worker's wages payable | Payout clearing, then Employer bank at once |
| Project funded | Project escrow | Employer bank |
| Milestone paid out | Payout clearing | Project escrow (net pay); the tax withheld moves back to Employer bank |
| Project closed | Employer bank | Project escrow (whatever is left) |
| Month locked, SDL payer | SDL expense (1% of gross) | SDL payable |

PostgreSQL enforces this. A deferred constraint trigger rejects any transaction whose journal doesn't balance, and triggers block `UPDATE` and `DELETE` on journals and postings. Mistakes are fixed with reversing journals.

## Rules the engine enforces

- **Clock-in:** the worker must be inside the site's geofence, with GPS accuracy of 100 m or better, and the selfie must be a new photo (a reused image is rejected by its SHA-256 hash). Rejected attempts are kept and shown to the manager with the reason.
- **Pay:** gross = minutes × hourly rate. During the month PAYE is withheld at the worker's effective rate on their expected monthly earnings, so an early payout never includes money owed to SARS. UIF is 1% from the worker and 1% from the employer, capped at R177.12 a month each.
- **Early payouts:** up to the employer's limit (50% in the demo) of net pay earned this month, less what's already been taken, including fees. Every request needs an `Idempotency-Key`: sending it again returns the first payout instead of paying twice. Requests for the same worker are serialised with a row lock, so parallel requests can't overdraw.
- **Lenders:** nobody can fund anything until Mvuzo staff have checked their number on the National Credit Regulator's register. They see an employer only if it agreed, and then only totals: no worker names, and no month with fewer than three people in it.
- **Lender limits:** what an employer owes (payouts on their way and fees included) can't pass the lender's limit. Payouts under one agreement are serialised with a row lock, so workers asking at the same moment can't pass it together.
- **Late repayments:** each month is due on the agreed day of the next month, whether or not payroll was run. From the day after, lender-funded early pay stops until the lender has been paid, and the employer can't accept another lender's offer. Workers are told early pay is paused, not why. Open shifts, milestones and essentials still come from the employer and carry on.
- **The worker's agreement:** the app shows who pays, the fee and what comes off payday pay. The request names the agreement the worker saw, and it's refused if the funder has changed since.
- **Bank webhooks:** signed with HMAC-SHA256 and checked in constant time. Duplicates are ignored; a settled payout can't later be marked failed.
- **Open shifts:** a worker can't take a shift while clocked in, or one that overlaps a shift they already have. When several tap at once, row locks let exactly one win; the rest are told someone else took it. They can clock in from 30 minutes before the start.
- **Paid in full:** open shifts and milestones don't count towards the early-pay limit and carry no fee. The limit applies only to ordinary shift pay.
- **Essentials:** come out of the same limit as early pay, with no fee. Phone numbers, meter numbers and amounts are checked before anything is issued.
- **Projects:** milestones can't add up to more than the budget. A milestone is split equally between its workers (the first gets any odd cent). A project can't close while one of its payouts is in flight.
- **Month end:** a month can't be locked until it has ended, nobody is still clocked in from it, and no payout is still in flight. Locking recalculates PAYE on the month's actual gross, posts the difference and, for employers who pay it, posts SDL. The payroll screen shows the EMP201 total (PAYE, both halves of UIF, SDL) and its due date: the 7th of the next month, or the Friday before when that's a weekend.
- **Time fixes:** the end time can't be in the future, a shift can't be longer than 16 hours, and a fix can't overlap time already recorded or reach back more than 31 days. Clocking out in the app cancels a waiting "forgot to clock out" request, so a shift is never paid twice. A month with fixes still waiting can't be locked, and a fix can't be added to a month that's already locked.
- **Lost phone:** the employer can issue a new app link, which stops the old one working, or deactivate a worker who isn't on shift.

Tax figures are SARS's 2027 tax year (1 March 2026 – 28 February 2027), from [Rates of Tax for Individuals](https://www.sars.gov.za/tax-rates/income-tax/rates-of-tax-for-individuals/). The UIF ceiling is R17,712 a month.

## API

Employer endpoints take `X-Api-Key`. Worker endpoints take `Authorization: Bearer <token>`. Only SHA-256 hashes of keys are stored.

| | |
|---|---|
| `POST /api/worker/clock-in`, `/clock-out` | `{siteId, lat, lng, accuracyM, selfie}` (selfie as base64 JPEG/PNG) |
| `GET /api/worker/me`, `/balance` | Profile and earnings: earned, paid in full, taken early, available now, still coming on payday |
| `POST /api/worker/payouts` | `{amount}` plus an `Idempotency-Key` header |
| `GET /api/worker/open-shifts`, `POST …/{id}/claim` | Shifts on offer and the worker's own; take one |
| `GET`, `POST /api/worker/corrections` | The worker's time fixes; ask for one: `{kind: FORGOT_OUT, endedAt, note}` or `{kind: MISSED_SHIFT, siteId, startedAt, endedAt, note}` |
| `GET /api/worker/payslips`, `/payslips/{yyyy-mm}` | Closed months, and the payslip for one |
| `GET`, `POST /api/worker/essentials` | The catalogue; buy `{type, network, recipient, amount}` with an `Idempotency-Key` |
| `GET /api/employer/dashboard` | Who's on site, workers' balances, clock-in activity, payouts |
| `POST /api/employer/workers`, `/sites` | Add a worker (returns their token once) or a geofenced site |
| `POST /api/employer/workers/{id}/reset-token`, `/active` | New app link; deactivate or reactivate |
| `POST /api/employer/settings` | Early-pay limit, fee, minimum, SDL, the address printed on payslips |
| `GET /api/employer/corrections`, `POST …/{id}/approve`, `…/{id}/reject` | Time fixes; a rejection needs a reason the worker can see |
| `GET /api/employer/payslips/{yyyy-mm}/{workerId}` | A worker's payslip |
| `GET`, `POST /api/employer/open-shifts`, `POST …/{id}/cancel` | Post an urgent shift with a bonus |
| `GET`, `POST /api/employer/projects` | Set a budget aside |
| `POST /api/employer/projects/{id}/milestones`, `…/{m}/verify`, `…/{m}/cancel`, `/close` | Milestones, payment on verification, return of what's left |
| `GET /api/employer/payroll/{yyyy-mm}` | Preview, or the locked run |
| `POST /api/employer/payroll/{yyyy-mm}/lock`, `/approve` | Close the month, then settle it |
| `GET /api/employer/payroll/{yyyy-mm}/bank-file` | CSV of salary payments |
| `GET /api/employer/ledger` | Trial balance |
| `GET`, `POST`, `DELETE /api/employer/simplepay`, `GET …/companies`, `…/employees`, `POST …/workers` | Connect a SimplePay company and match workers to its employees |
| `GET /api/employer/simplepay/payroll/{yyyy-mm}`, `POST …/send`, `…/read` | Send a locked month to SimplePay, then fetch its figures to compare |
| `GET /api/employer/funding` | Who funds early pay, offers, what's owed month by month |
| `POST /api/employer/funding/seeking`, `/offers/{id}/accept`, `…/{id}/decline`, `/end`, `/repayments` | Agree to be shown to lenders; answer an offer; end the agreement; pay a month back |
| `POST /api/lenders/sign-up` | Open a lender account (returns the key once); off on the public demo |
| `GET /api/lender/dashboard`, `POST /api/lender/offers`, `…/{id}/withdraw`, `/api/lender/agreements/{id}/pause` | The lender's page. Needs `X-Lender-Key` |
| `GET /api/staff/lenders`, `POST …/{id}/status` | Verify or suspend a lender. Needs `X-Staff-Key`; off unless `MVUZO_STAFF_KEY` is set |
| `POST /webhooks/payouts` | Bank settlement events, `X-Mvuzo-Signature` required |

## SimplePay

SimplePay can do the final payroll: tax, payslips and SARS files. Mvuzo sends each locked month's hours, hourly rate, bonuses and what was already paid early (as a repayment of advance), then shows SimplePay's gross, PAYE, UIF and net pay under its own.

- **Switching it on:** put an API key from SimplePay (Manage Users, then Add API User) in `MVUZO_SIMPLEPAY_KEY`, or in `~/.config/mvuzo/simplepay.key` when using `run.sh`. Without a key the feature is hidden.
- **One key, one employer:** the server holds a single key, so only one employer on it can connect.
- **Monthly pay only:** an employee's SimplePay payslip must end on the last day of the month.
- **Sundays and public holidays:** their hours are sent date by date. SimplePay pays them at higher rates, and also pays hourly workers for public holidays they didn't work. Mvuzo does neither, so the two can differ. Public holidays follow the Public Holidays Act; extra ones the President declares go in `mvuzo.simplepay.declared-holidays`.
- **Hourly pay:** sending sets the person to hourly paid in SimplePay, at their Mvuzo rate.
- **Finalising** is a click inside SimplePay; its API documentation has no call for it. A finalised payslip is never changed.
- **Payday uses SimplePay's figures:** with SimplePay connected, a month can only be approved once every payslip is finalised there and takes off exactly the early pay Mvuzo recorded. Approving fetches the figures one last time, posts the difference to the ledger, and the bank file, payslips and EMP201 total all use SimplePay's amounts. Employers without SimplePay are paid on Mvuzo's own figures.

## What's simulated

- **Vouchers:** airtime, data, electricity and grocery codes are random numbers. A real launch needs a VAS provider.
- **Payouts:** the bank is a stand-in that calls the webhook back after 1.5 seconds. Accounts ending in 0000 fail, so the reversal path can be seen. A real launch needs a licensed payment partner and a check of how South African rules treat earned-wage access.
- **Lenders:** the demo lender is made up, and repayments go through the same stand-in bank. Before real money: legal advice on the National Credit Act (including whether Mvuzo itself must register, and what a worker must sign for the deduction), a signed repayment agreement with each employer, and a payment partner that can pay out of each lender's own account. Mvuzo's own charge to lenders or employers isn't built.
- **Selfies:** stored and checked for reuse, but not matched against the worker's face.
- **PAYE:** salary-only. No medical aid credits, retirement fund deductions or directives. Bonuses and milestones are taxed at the worker's effective rate during the month and trued up at month end like the rest of their pay.
- **Overtime:** every hour is paid at the ordinary rate. Overtime, Sunday and public-holiday rates aren't calculated; the payslip shows Sunday hours and says so.
- **Notifications:** the app shows a browser notification for new open shifts while it's open. Push to a closed app would need a push service.
- **Bank file:** plain CSV, not a bank's bulk-payment format.
- **GPS:** a rooted phone can fake its location. The geofence raises the bar but doesn't remove the risk.

## Layout

```
src/main/java/com/mvuzo/
  work/      clock-in/out, geofence, selfies, open shifts, time fixes, worker API
  pay/       SARS tax table, PAYE, UIF, earnings postings
  ledger/    double-entry ledger
  payout/    early payouts, instant payouts, essentials, bank provider, signed webhooks
  payroll/   month-end lock, SDL, EMP201, approve, bank file, payslips
  simplepay/ sends a locked month to SimplePay and reads its figures back
  funding/   lenders, offers, limits, repayments, staff checks
  employer/  employers, sites, workers, projects, dashboard API
  dev/       demo data
src/main/resources/db/migration/   schema, ledger triggers
src/main/resources/static/         employer dashboard, lender page (lender.html), staff page (staff.html)
                                  theme.css/theme.js: colours, Inter font, light and dark; ui.css/ui.js: sidebar, panels, tables
src/main/resources/static/app/     worker phone app (installable PWA) and the printable payslip
```
