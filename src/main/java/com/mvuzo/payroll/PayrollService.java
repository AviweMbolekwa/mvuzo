package com.mvuzo.payroll;

import static com.mvuzo.ledger.Ledger.credit;
import static com.mvuzo.ledger.Ledger.debit;

import com.mvuzo.common.ApiException;
import com.mvuzo.common.Money;
import com.mvuzo.common.Times;
import com.mvuzo.employer.Directory;
import com.mvuzo.employer.Directory.Worker;
import com.mvuzo.funding.RepaymentService;
import com.mvuzo.ledger.Ledger;
import com.mvuzo.ledger.Ledger.Kind;
import com.mvuzo.pay.PayCalculator;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Month-end payroll. Locking a month recalculates PAYE on actual earnings, posts the difference,
 * and works out what each worker is still owed after their early payouts. Approving it settles
 * those amounts and produces the bank payment file.
 */
// A month's payroll goes OPEN (still a preview) -> LOCKED (figures saved) -> APPROVED (payday)
@Service
public class PayrollService {

    // One worker's figures for the month. payeEstimated = tax taken off shift by shift;
    // payeFinal = the correct tax for the whole month; payeAdjustment = the difference;
    // advances = paid early; netDue = what's still owed to them on payday
    public record Line(UUID workerId, String workerName, String bankName, String accountLast4, int minutes,
                       BigDecimal gross, BigDecimal payeEstimated, BigDecimal payeFinal, BigDecimal payeAdjustment,
                       BigDecimal uif, BigDecimal netAccrued, BigDecimal advances, BigDecimal fees,
                       BigDecimal netDue, BigDecimal otherDeductions) {}

    // The whole month: every worker's line, the totals, what goes to SARS, anything stopping the lock, anything
    // stopping approval once it's locked, and whose figures were paid (MVUZO or SIMPLEPAY)
    public record Run(String period, String status, Instant lockedAt, Instant approvedAt, List<Line> lines,
                      Totals totals, Emp201 sars, List<String> blockers, List<String> waiting, String settledBy) {}

    /** What the employer pays SARS for the month on the EMP201 return. */
    public record Emp201(BigDecimal paye, BigDecimal uif, BigDecimal sdl, BigDecimal total, LocalDate dueBy) {}

    // The Skills Development Levy is 1% of payroll
    static final BigDecimal SDL_RATE = new BigDecimal("0.01");

    // The month's totals across all workers
    public record Totals(BigDecimal gross, BigDecimal paye, BigDecimal uif, BigDecimal advances, BigDecimal fees,
                         BigDecimal netDue) {}

    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final Directory directory;
    private final PayCalculator pay;
    private final Ledger ledger;
    private final RepaymentService repayments;
    private final FinalPayroll finals;

    public PayrollService(JdbcTemplate jdbc, Clock clock, Directory directory, PayCalculator pay, Ledger ledger,
                          RepaymentService repayments, FinalPayroll finals) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.directory = directory;
        this.pay = pay;
        this.ledger = ledger;
        this.repayments = repayments;
        this.finals = finals;
    }

    /** The saved run if the month is locked, otherwise a live preview. */
    public Run get(UUID employerId, YearMonth period) {
        // Has this month been locked already?
        RunRow row = runRow(employerId, period);
        // Not locked: work the figures out fresh, and list anything that stops locking
        if (row == null) {
            List<Line> lines = compute(employerId, period);
            Totals t = totals(lines);
            return new Run(period.toString(), "OPEN", null, null, lines, t,
                    emp201(period, t, sdlFor(employerId, t.gross()), t.uif()), blockers(employerId, period),
                    List.of(), "MVUZO");
        }
        // Locked: show the figures that were saved when it was locked
        List<Line> lines = savedLines(row.id());
        Totals t = totals(lines);
        return new Run(period.toString(), row.status(), row.lockedAt(), row.approvedAt(), lines, t,
                emp201(period, t, row.sdl(), row.employerUif() == null ? t.uif() : row.employerUif()), List.of(),
                waiting(employerId, row, lines), row.settledBy());
    }

    // What must still happen at SimplePay before this month can be approved (empty = nothing)
    private List<String> waiting(UUID employerId, RunRow row, List<Line> lines) {
        return row.status().equals("LOCKED") && finals.decides(employerId)
                ? finals.ask(row.id(), lines, false).waiting() : List.of();
    }

    // Lock a month: save every worker's final figures and correct their tax
    @Transactional
    public Run lock(UUID employerId, YearMonth period) {
        // Lock the employer row so two clicks can't lock the same month twice
        jdbc.queryForObject("select id from employer where id = ? for update", UUID.class, employerId);
        // Already locked
        if (runRow(employerId, period) != null) {
            throw ApiException.conflict("already_locked", "Payroll for " + period + " is already locked");
        }
        // Anything unfinished (people still clocked in, payouts on their way, fixes waiting) stops the lock
        List<String> blockers = blockers(employerId, period);
        if (!blockers.isEmpty()) {
            throw ApiException.unprocessable("cannot_lock", String.join(" ", blockers));
        }
        // Work out every worker's figures and the skills levy
        List<Line> lines = compute(employerId, period);
        BigDecimal sdl = sdlFor(employerId, totals(lines).gross());
        // Save the month as LOCKED
        UUID runId = jdbc.queryForObject("""
                insert into payroll_run(employer_id, pay_period, status, locked_at, sdl)
                values (?, ?, 'LOCKED', ?, ?) returning id""", UUID.class,
                employerId, period.toString(), Times.db(clock.instant()), sdl);
        // Record the skills levy the employer now owes
        if (sdl.signum() > 0) {
            ledger.post("SDL", runId, "Skills Development Levy for " + period, List.of(
                    debit(Ledger.sdlExpense(employerId), Kind.EXPENSE, sdl),
                    credit(Ledger.sdlPayable(employerId), Kind.LIABILITY, sdl)));
        }
        // Save each worker's line
        for (Line l : lines) {
            jdbc.update("""
                    insert into payroll_line(run_id, worker_id, minutes, gross, paye_estimated, paye_final,
                        paye_adjustment, uif, net_accrued, advances, fees, net_due)
                    values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                    runId, l.workerId(), l.minutes(), l.gross(), l.payeEstimated(), l.payeFinal(),
                    l.payeAdjustment(), l.uif(), l.netAccrued(), l.advances(), l.fees(), l.netDue());
            // Correct the tax: if too little was taken during the month, the worker owes the difference to SARS;
            // if too much was taken, it goes back to the worker
            BigDecimal adj = l.payeAdjustment();
            if (adj.signum() > 0) {
                ledger.post("PAYE_ADJUSTMENT", runId, l.workerName() + " PAYE true-up for " + period, List.of(
                        debit(Ledger.wagesPayable(l.workerId()), Kind.LIABILITY, adj),
                        credit(Ledger.payePayable(employerId), Kind.LIABILITY, adj)));
            } else if (adj.signum() < 0) {
                ledger.post("PAYE_ADJUSTMENT", runId, l.workerName() + " PAYE refund for " + period, List.of(
                        debit(Ledger.payePayable(employerId), Kind.LIABILITY, adj.negate()),
                        credit(Ledger.wagesPayable(l.workerId()), Kind.LIABILITY, adj.negate())));
            }
        }
        return get(employerId, period);
    }

    // Approve a locked month: payday. Each worker's remaining pay leaves the employer's bank account.
    @Transactional
    public Run approve(UUID employerId, YearMonth period) {
        // Load and lock the month's run
        RunRow row = jdbc.query("select * from payroll_run where employer_id = ? and pay_period = ? for update",
                RUN_ROW, employerId, period.toString()).stream().findFirst().orElse(null);
        // It must be locked first, and not approved already
        if (row == null) {
            throw ApiException.unprocessable("not_locked", "Lock payroll for " + period + " before approving it");
        }
        if (!row.status().equals("LOCKED")) {
            throw ApiException.conflict("already_approved", "Payroll for " + period + " is already approved");
        }
        // SimplePay does this employer's final payroll: its figures replace ours before anyone is paid
        if (finals.decides(employerId)) useFinalFigures(employerId, period, row);
        // For each worker still owed money: pay it from the employer's bank account
        for (Line l : savedLines(row.id())) {
            if (l.netDue().signum() > 0) {
                ledger.post("PAYDAY_SETTLED", row.id(), l.workerName() + " salary for " + period, List.of(
                        debit(Ledger.wagesPayable(l.workerId()), Kind.LIABILITY, l.netDue()),
                        credit(Ledger.employerBank(employerId), Kind.ASSET, l.netDue())));
            }
        }
        // Mark the month approved
        jdbc.update("update payroll_run set status = 'APPROVED', approved_at = ? where id = ?",
                Times.db(clock.instant()), row.id());
        // Payday is also when a lender who funded this month's early pay is paid back
        repayments.repayMonth(employerId, period);
        return get(employerId, period);
    }

    // Put SimplePay's figures in the saved lines, and post the difference so the ledger agrees with them
    private void useFinalFigures(UUID employerId, YearMonth period, RunRow row) {
        List<Line> lines = savedLines(row.id());
        FinalPayroll.Answer answer = finals.ask(row.id(), lines, true);
        if (!answer.waiting().isEmpty()) {
            throw ApiException.unprocessable("not_final", String.join(" ", answer.waiting()));
        }
        finals.keepOurs(row.id());
        BigDecimal sdl = Money.ZERO, employerUif = Money.ZERO;
        for (Line l : lines) {
            FinalPayroll.Figures f = answer.figures().get(l.workerId());
            // Whatever is taken off besides tax, UIF and early pay: medical aid, a garnishee order and so on
            BigDecimal other = f.gross().subtract(f.paye()).subtract(f.uif()).subtract(l.advances()).subtract(l.fees())
                    .subtract(f.netPay());
            // Each leg is the change from our figure to theirs. A negative change simply lands on the other side.
            List<Ledger.Leg> legs = List.of(
                    debit(Ledger.wagesExpense(employerId), Kind.EXPENSE, f.gross().subtract(l.gross())),
                    credit(Ledger.wagesPayable(l.workerId()), Kind.LIABILITY, f.netPay().subtract(l.netDue())),
                    credit(Ledger.payePayable(employerId), Kind.LIABILITY, f.paye().subtract(l.payeFinal())),
                    credit(Ledger.uifPayable(employerId), Kind.LIABILITY, f.uif().subtract(l.uif())),
                    credit(Ledger.deductionsPayable(employerId), Kind.LIABILITY, other),
                    // The employer's own UIF and other contributions on top of the pay
                    debit(Ledger.uifExpense(employerId), Kind.EXPENSE, f.employerUif().subtract(l.uif())),
                    credit(Ledger.uifPayable(employerId), Kind.LIABILITY, f.employerUif().subtract(l.uif())),
                    debit(Ledger.contributionsExpense(employerId), Kind.EXPENSE, f.employerOther()),
                    credit(Ledger.deductionsPayable(employerId), Kind.LIABILITY, f.employerOther()));
            // Nothing to post when both sides agree
            if (legs.stream().anyMatch(leg -> leg.amount().signum() != 0)) {
                ledger.post("SIMPLEPAY_FINAL", row.id(), l.workerName() + " final payroll for " + period, legs);
            }
            jdbc.update("""
                    update payroll_line set gross = ?, paye_final = ?, paye_adjustment = ? - paye_estimated, uif = ?,
                        net_due = ?, other_deductions = ? where run_id = ? and worker_id = ?""",
                    f.gross(), f.paye(), f.paye(), f.uif(), f.netPay(), other, row.id(), l.workerId());
            sdl = sdl.add(f.sdl());
            employerUif = employerUif.add(f.employerUif());
        }
        // The skills levy for the whole month, and note whose figures these are
        BigDecimal change = sdl.subtract(row.sdl());
        if (change.signum() != 0) {
            ledger.post("SDL", row.id(), "Skills Development Levy for " + period + ", final payroll", List.of(
                    debit(Ledger.sdlExpense(employerId), Kind.EXPENSE, change),
                    credit(Ledger.sdlPayable(employerId), Kind.LIABILITY, change)));
        }
        jdbc.update("update payroll_run set settled_by = 'SIMPLEPAY', sdl = ?, employer_uif = ? where id = ?",
                sdl, employerUif, row.id());
    }

    /** A plain CSV of payments. A real launch would output the bank's own bulk-payment format. */
    public String bankFile(UUID employerId, YearMonth period) {
        // Only an approved month has a bank file
        RunRow row = runRow(employerId, period);
        if (row == null || !row.status().equals("APPROVED")) {
            throw ApiException.unprocessable("not_approved", "Approve payroll for " + period + " first");
        }
        // The header row, then one row per worker who is still owed money
        StringBuilder csv = new StringBuilder("account_holder,bank,account_last4,amount,reference\n");
        for (Line l : savedLines(row.id())) {
            if (l.netDue().signum() > 0) {
                csv.append(csvField(l.workerName())).append(',').append(csvField(l.bankName())).append(',')
                        .append(l.accountLast4()).append(',').append(l.netDue().toPlainString()).append(',')
                        .append("MVUZO SALARY ").append(period).append('\n');
            }
        }
        return csv.toString();
    }

    // The reasons a month can't be locked yet (an empty list means it can)
    List<String> blockers(UUID employerId, YearMonth period) {
        List<String> blockers = new ArrayList<>();
        // The month must be over
        if (!period.isBefore(Times.period(clock.instant()))) {
            blockers.add(period + " has not ended yet.");
        }
        // Nobody may still be clocked in from a shift that started that month
        List<String> open = jdbc.queryForList("""
                select w.full_name from work_session s join worker w on w.id = s.worker_id
                where w.employer_id = ? and s.ended_at is null and s.started_at < ?
                order by w.full_name""", String.class, employerId,
                Times.db(period.plusMonths(1).atDay(1).atStartOfDay(Times.SA).toInstant()));
        if (!open.isEmpty()) {
            blockers.add("Still clocked in from that month: " + String.join(", ", open) + ".");
        }
        // No early payout from that month may still be on its way to a bank
        Long pending = jdbc.queryForObject("""
                select count(*) from payout p join worker w on w.id = p.worker_id
                where w.employer_id = ? and p.pay_period = ? and p.status = 'PENDING'""",
                Long.class, employerId, period.toString());
        if (pending != null && pending > 0) {
            blockers.add(pending + " early payout(s) are still being processed.");
        }
        // No time fix from that month may still be waiting for the employer's decision
        Long fixes = jdbc.queryForObject("""
                select count(*) from time_correction where employer_id = ? and pay_period = ? and status = 'PENDING'""",
                Long.class, employerId, period.toString());
        if (fixes != null && fixes > 0) {
            blockers.add(fixes + " time fix(es) from workers are waiting for your decision.");
        }
        return blockers;
    }

    // Work out every worker's figures for the month
    List<Line> compute(UUID employerId, YearMonth period) {
        String p = period.toString();
        List<Line> lines = new ArrayList<>();
        for (Worker w : directory.workers(employerId)) {
            // Add up this worker's shifts...
            var s = jdbc.queryForMap("""
                    select coalesce(sum(minutes), 0) as minutes, coalesce(sum(gross), 0) as gross,
                           coalesce(sum(paye), 0) as paye, coalesce(sum(uif), 0) as uif, coalesce(sum(net), 0) as net,
                           count(*) as shifts
                    from work_session where worker_id = ? and pay_period = ?""", w.id(), p);
            // ...their bonuses and milestones...
            var x = jdbc.queryForMap("""
                    select coalesce(sum(gross), 0) as gross, coalesce(sum(paye), 0) as paye,
                           coalesce(sum(uif), 0) as uif, coalesce(sum(net), 0) as net, count(*) as n
                    from extra_earning where worker_id = ? and pay_period = ?""", w.id(), p);
            // ...and the early payouts that reached their bank (with fees)
            var a = jdbc.queryForMap("""
                    select coalesce(sum(amount), 0) as advances, coalesce(sum(fee), 0) as fees, count(*) as payouts
                    from payout where worker_id = ? and pay_period = ? and status = 'SETTLED'""", w.id(), p);
            // Skip a worker who had no shifts, extras or payouts this month
            if (((Number) s.get("shifts")).longValue() == 0 && ((Number) x.get("n")).longValue() == 0
                    && ((Number) a.get("payouts")).longValue() == 0) {
                continue;
            }
            // Combine shifts and extras
            BigDecimal gross = Money.round(((BigDecimal) s.get("gross")).add((BigDecimal) x.get("gross")));
            BigDecimal payeEst = Money.round(((BigDecimal) s.get("paye")).add((BigDecimal) x.get("paye")));
            BigDecimal net = Money.round(((BigDecimal) s.get("net")).add((BigDecimal) x.get("net")));
            BigDecimal uifTotal = Money.round(((BigDecimal) s.get("uif")).add((BigDecimal) x.get("uif")));
            BigDecimal advances = Money.round((BigDecimal) a.get("advances"));
            BigDecimal fees = Money.round((BigDecimal) a.get("fees"));
            // The correct tax for the whole month, and how far off the shift-by-shift tax was
            BigDecimal payeFinal = pay.monthlyPaye(gross, w.dateOfBirth());
            BigDecimal adj = payeFinal.subtract(payeEst);
            // Still owed on payday = net earned - tax correction - paid early - fees
            BigDecimal due = net.subtract(adj).subtract(advances).subtract(fees);
            lines.add(new Line(w.id(), w.fullName(), w.bankName(), w.accountLast4(),
                    ((Number) s.get("minutes")).intValue(), gross, payeEst, payeFinal, adj,
                    uifTotal, net, advances, fees, due, Money.ZERO));
        }
        return lines;
    }

    // The lines saved when the month was locked, sorted by worker name
    private List<Line> savedLines(UUID runId) {
        return jdbc.query("""
                select l.*, w.full_name, w.bank_name, w.account_last4
                from payroll_line l join worker w on w.id = l.worker_id
                where l.run_id = ? order by w.full_name""", (rs, i) -> new Line(
                rs.getObject("worker_id", UUID.class), rs.getString("full_name"), rs.getString("bank_name"),
                rs.getString("account_last4"), rs.getInt("minutes"), rs.getBigDecimal("gross"),
                rs.getBigDecimal("paye_estimated"), rs.getBigDecimal("paye_final"),
                rs.getBigDecimal("paye_adjustment"), rs.getBigDecimal("uif"), rs.getBigDecimal("net_accrued"),
                rs.getBigDecimal("advances"), rs.getBigDecimal("fees"), rs.getBigDecimal("net_due"),
                rs.getBigDecimal("other_deductions")), runId);
    }

    // Add up all the lines (a negative amount due counts as 0 in the total paid on payday)
    private static Totals totals(List<Line> lines) {
        BigDecimal gross = Money.ZERO, paye = Money.ZERO, uif = Money.ZERO, adv = Money.ZERO, fees = Money.ZERO,
                due = Money.ZERO;
        for (Line l : lines) {
            gross = gross.add(l.gross());
            paye = paye.add(l.payeFinal());
            uif = uif.add(l.uif());
            adv = adv.add(l.advances());
            fees = fees.add(l.fees());
            due = due.add(l.netDue().max(BigDecimal.ZERO));
        }
        return new Totals(gross, paye, uif, adv, fees, due);
    }

    // One row of the payroll_run table
    private record RunRow(UUID id, String status, Instant lockedAt, Instant approvedAt, BigDecimal sdl,
                          BigDecimal employerUif, String settledBy) {}

    private static final org.springframework.jdbc.core.RowMapper<RunRow> RUN_ROW = (rs, i) -> new RunRow(
            rs.getObject("id", UUID.class), rs.getString("status"), Times.instant(rs, "locked_at"),
            Times.instant(rs, "approved_at"), Money.round(rs.getBigDecimal("sdl")),
            rs.getBigDecimal("employer_uif"), rs.getString("settled_by"));

    // This employer's run for a month, or null if the month isn't locked yet
    private RunRow runRow(UUID employerId, YearMonth period) {
        return jdbc.query("select * from payroll_run where employer_id = ? and pay_period = ?", RUN_ROW,
                employerId, period.toString()).stream().findFirst().orElse(null);
    }

    // The skills levy: 1% of the month's gross, but only if the employer pays the levy
    private BigDecimal sdlFor(UUID employerId, BigDecimal gross) {
        return directory.employer(employerId).sdlLiable() ? Money.round(gross.multiply(SDL_RATE)) : Money.ZERO;
    }

    /** PAYE, both halves of UIF and SDL, due by the 7th of the next month (earlier if that's a weekend). */
    static Emp201 emp201(YearMonth period, Totals t, BigDecimal sdl, BigDecimal employerUif) {
        // UIF is paid twice over: the worker's 1% and the employer's matching 1%
        BigDecimal uif = t.uif().add(employerUif);
        // Due on the 7th of next month; moved back to Friday if the 7th is a Saturday or Sunday
        LocalDate due = period.plusMonths(1).atDay(7);
        if (due.getDayOfWeek() == DayOfWeek.SATURDAY) due = due.minusDays(1);
        if (due.getDayOfWeek() == DayOfWeek.SUNDAY) due = due.minusDays(2);
        return new Emp201(t.paye(), uif, sdl, t.paye().add(uif).add(sdl), due);
    }

    // Make a name safe to put in a CSV file. A leading = + - or @ could run as a formula in a spreadsheet,
    // so it gets a ' in front; values with a comma or quote are wrapped in quotes.
    private static String csvField(String value) {
        String v = value.startsWith("=") || value.startsWith("+") || value.startsWith("-") || value.startsWith("@")
                ? "'" + value : value;
        return v.contains(",") || v.contains("\"") ? "\"" + v.replace("\"", "\"\"") + "\"" : v;
    }
}
