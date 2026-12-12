# Mvuzo

Workers clock in at the job site with GPS and a selfie. Each verified shift becomes net pay in a double-entry ledger straight away, and workers can take part of what they've already earned before payday. At month end the employer locks payroll, PAYE is recalculated on actual earnings, and one approval settles everyone's salary and produces the bank payment file.

*Umvuzo* is isiXhosa and isiZulu for wages or reward.

This repo is the backend engine (Java 21, Spring Boot 3, PostgreSQL) plus a small employer dashboard. Payouts go to a simulated bank, so no real money moves.

## Run it

```bash
./run.sh
```

Then open http://localhost:8080. The first start downloads PostgreSQL 16 into the project and loads a demo company: five workers, last month's and this month's shifts, a few early payouts and one rejected clock-in. The employer key and worker tokens are written to `data/demo-credentials.txt`.

Needs Java 21 and Maven. No Docker or database install.

```bash
mvn test   # 15 tests, against a real PostgreSQL
```

## How the money moves

Every action posts a journal to an append-only ledger. Debits are positive, credits negative, and every journal sums to zero.

| Event | Debit | Credit |
|---|---|---|
| Shift verified at clock-out | Wages expense (gross) · UIF expense (employer's 1%) | Worker's wages payable (net) · PAYE payable · UIF payable (both halves) |
| Worker takes an early payout | Worker's wages payable (amount + fee) | Payout clearing · Fee income |
| Bank confirms the payout | Payout clearing | Employer bank |
| Bank rejects the payout | Payout clearing · Fee income | Worker's wages payable (a reversal) |
| Month locked | PAYE difference between estimate and final, either way |  |
| Payroll approved | Worker's wages payable (what's left) | Employer bank |

PostgreSQL enforces this. A deferred constraint trigger rejects any transaction whose journal doesn't balance, and triggers block `UPDATE` and `DELETE` on journals and postings. Mistakes are fixed with reversing journals.

## Rules the engine enforces

- **Clock-in:** the worker must be inside the site's geofence, with GPS accuracy of 100 m or better, and the selfie must be a new photo (a reused image is rejected by its SHA-256 hash). Rejected attempts are kept and shown to the manager with the reason.
- **Pay:** gross = minutes × hourly rate. During the month PAYE is withheld at the worker's effective rate on their expected monthly earnings, so an early payout never includes money owed to SARS. UIF is 1% from the worker and 1% from the employer, capped at R177.12 a month each.
- **Early payouts:** up to the employer's limit (50% in the demo) of net pay earned this month, less what's already been taken, including fees. Every request needs an `Idempotency-Key`: sending it again returns the first payout instead of paying twice. Requests for the same worker are serialised with a row lock, so parallel requests can't overdraw.
- **Bank webhooks:** signed with HMAC-SHA256 and checked in constant time. Duplicates are ignored; a settled payout can't later be marked failed.
- **Month end:** a month can't be locked until it has ended, nobody is still clocked in from it, and no payout is still in flight. Locking recalculates PAYE on the month's actual gross and posts the difference.

Tax figures are SARS's 2027 tax year (1 March 2026 – 28 February 2027), from [Rates of Tax for Individuals](https://www.sars.gov.za/tax-rates/income-tax/rates-of-tax-for-individuals/). The UIF ceiling is R17,712 a month.

## API

Employer endpoints take `X-Api-Key`. Worker endpoints take `Authorization: Bearer <token>`. Only SHA-256 hashes of keys are stored.

| | |
|---|---|
| `POST /api/worker/clock-in`, `/clock-out` | `{siteId, lat, lng, accuracyM, selfie}` (selfie as base64 JPEG/PNG) |
| `GET /api/worker/balance` | Earned this month, already taken, available now |
| `POST /api/worker/payouts` | `{amount}` plus an `Idempotency-Key` header |
| `GET /api/employer/dashboard` | Who's on site, workers' balances, clock-in activity, payouts |
| `POST /api/employer/workers`, `/sites` | Add a worker (returns their token once) or a geofenced site |
| `GET /api/employer/payroll/{yyyy-mm}` | Preview, or the locked run |
| `POST /api/employer/payroll/{yyyy-mm}/lock`, `/approve` | Close the month, then settle it |
| `GET /api/employer/payroll/{yyyy-mm}/bank-file` | CSV of salary payments |
| `GET /api/employer/ledger` | Trial balance |
| `POST /webhooks/payouts` | Bank settlement events, `X-Mvuzo-Signature` required |

## What's simulated

- **Payouts:** the bank is a stand-in that calls the webhook back after 1.5 seconds. Accounts ending in 0000 fail, so the reversal path can be seen. A real launch needs a licensed payment partner and a check of how South African rules treat earned-wage access.
- **Selfies:** stored and checked for reuse, but not matched against the worker's face.
- **PAYE:** salary-only. No medical aid credits, retirement fund deductions or directives, and SDL isn't posted.
- **Bank file:** plain CSV, not a bank's bulk-payment format.
- **GPS:** a rooted phone can fake its location. The geofence raises the bar but doesn't remove the risk.

## Layout

```
src/main/java/com/mvuzo/
  work/      clock-in/out, geofence, selfies, worker API
  pay/       SARS tax table, PAYE and UIF
  ledger/    double-entry ledger
  payout/    early payouts, bank provider, signed webhooks
  payroll/   month-end lock, approve, bank file
  employer/  employers, sites, workers, dashboard API
  dev/       demo data
src/main/resources/db/migration/   schema, ledger triggers
src/main/resources/static/         employer dashboard
```
