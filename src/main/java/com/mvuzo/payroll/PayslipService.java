package com.mvuzo.payroll;

import com.mvuzo.common.ApiException;
import com.mvuzo.common.Money;
import com.mvuzo.common.Times;
import com.mvuzo.employer.Directory;
import com.mvuzo.employer.Directory.Employer;
import com.mvuzo.employer.Directory.Worker;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Builds a worker's payslip from a locked payroll month. The lines are what section 33 of the Basic
 * Conditions of Employment Act asks for: employer name and address, worker name and occupation, the
 * period, pay, each deduction and what it is for, what was actually paid, the rate and the hours.
 */
@Service
public class PayslipService {

    // One line on the payslip: what it is, how it was worked out, and the amount
    public record Line(String label, String detail, BigDecimal amount) {}

    // One payment the worker received before payday
    public record PaidOut(Instant at, String label, BigDecimal amount) {}

    // Totals since the start of the tax year (1 March)
    public record YearToDate(String taxYear, BigDecimal gross, BigDecimal paye, BigDecimal uif) {}

    // Everything printed on one payslip
    public record Payslip(String period, LocalDate from, LocalDate to, String status, Instant approvedAt,
                          String employerName, String employerAddress, String workerName, String occupation,
                          String workerRef, String bank, BigDecimal hourlyRate, BigDecimal hoursWorked,
                          BigDecimal sundayHours, int shifts, List<Line> earnings, BigDecimal gross,
                          List<Line> deductions, BigDecimal totalDeductions, BigDecimal netPay,
                          List<PaidOut> paidBeforePayday, BigDecimal paidBeforePaydayTotal, BigDecimal paidOnPayday,
                          BigDecimal totalPaid, BigDecimal employerUif, BigDecimal employerSdl, YearToDate yearToDate,
                          List<String> notes) {}

    // One row in the worker's list of payslips
    public record Summary(String period, String status, Instant approvedAt, BigDecimal gross, BigDecimal totalPaid) {}

    private final JdbcTemplate jdbc;
    private final Directory directory;
    private final FinalPayroll finals;

    public PayslipService(JdbcTemplate jdbc, Directory directory, FinalPayroll finals) {
        this.jdbc = jdbc;
        this.directory = directory;
        this.finals = finals;
    }

    // The worker's payslips, newest month first (what was paid = paid on payday + paid early)
    public List<Summary> list(UUID workerId) {
        return jdbc.query("""
                select r.pay_period, r.status, r.approved_at, l.gross, l.net_due + l.advances as paid
                from payroll_line l join payroll_run r on r.id = l.run_id
                where l.worker_id = ? order by r.pay_period desc""", (rs, i) -> new Summary(
                rs.getString("pay_period"), rs.getString("status"), Times.instant(rs, "approved_at"),
                Money.round(rs.getBigDecimal("gross")), Money.round(rs.getBigDecimal("paid"))), workerId);
    }

    // A worker asks for their own payslip
    public Payslip forWorker(UUID workerId, YearMonth period) {
        return build(directory.worker(workerId), period);
    }

    // An employer asks for a worker's payslip (only for their own workers)
    public Payslip forEmployer(UUID employerId, UUID workerId, YearMonth period) {
        return build(directory.workerOf(employerId, workerId), period);
    }

    // Put the payslip together
    private Payslip build(Worker w, YearMonth period) {
        String p = period.toString();
        // The worker's line from that month's payroll run (no run yet = no payslip)
        Map<String, Object> l = jdbc.queryForList("""
                select l.*, r.status, r.approved_at, r.sdl as run_sdl, r.settled_by
                from payroll_line l join payroll_run r on r.id = l.run_id
                where l.worker_id = ? and r.pay_period = ? and r.employer_id = ?""", w.id(), p, w.employerId())
                .stream().findFirst().orElseThrow(() -> ApiException.notFound("Payslip for " + p));
        // The employer, for its name and address
        Employer e = directory.employer(w.employerId());

        // Earnings, each with how it was worked out
        List<Line> earnings = new ArrayList<>();
        // Add up ordinary shifts and open shifts separately: their minutes, pay and how many there were
        var ordinary = jdbc.queryForMap("""
                select coalesce(sum(minutes), 0) as minutes, coalesce(sum(gross), 0) as gross, count(*) as n
                from work_session where worker_id = ? and pay_period = ? and open_shift_id is null""", w.id(), p);
        var open = jdbc.queryForMap("""
                select coalesce(sum(minutes), 0) as minutes, coalesce(sum(gross), 0) as gross, count(*) as n
                from work_session where worker_id = ? and pay_period = ? and open_shift_id is not null""", w.id(), p);
        // One earnings line for each kind of shift the worker did this month
        int ordinaryMinutes = ((Number) ordinary.get("minutes")).intValue();
        int openMinutes = ((Number) open.get("minutes")).intValue();
        if (ordinaryMinutes > 0) {
            earnings.add(new Line("Hours worked", hours(ordinaryMinutes) + " h at " + rand(w.hourlyRate()) + " an hour",
                    Money.round((BigDecimal) ordinary.get("gross"))));
        }
        if (openMinutes > 0) {
            long n = ((Number) open.get("n")).longValue();
            earnings.add(new Line("Open shifts", n + (n == 1 ? " shift, " : " shifts, ") + hours(openMinutes)
                    + " h at " + rand(w.hourlyRate()) + " an hour", Money.round((BigDecimal) open.get("gross"))));
        }
        // Open-shift bonuses, as one line
        var bonus = jdbc.queryForMap("""
                select coalesce(sum(gross), 0) as gross, count(*) as n from extra_earning
                where worker_id = ? and pay_period = ? and kind = 'SHIFT_BONUS'""", w.id(), p);
        if (((Number) bonus.get("n")).longValue() > 0) {
            earnings.add(new Line("Open-shift bonuses", bonus.get("n") + " paid", Money.round((BigDecimal) bonus.get("gross"))));
        }
        // One line for each milestone paid this month, named after the milestone and its project
        jdbc.query("""
                select x.gross, m.name as milestone, pr.name as project from extra_earning x
                join milestone m on m.id = x.ref_id join project pr on pr.id = m.project_id
                where x.worker_id = ? and x.pay_period = ? and x.kind = 'MILESTONE' order by x.created_at""",
                rs -> {
                    earnings.add(new Line("Milestone: " + rs.getString("milestone"), rs.getString("project"),
                            Money.round(rs.getBigDecimal("gross"))));
                }, w.id(), p);

        // The month's final figures from the payroll run
        BigDecimal gross = Money.round((BigDecimal) l.get("gross"));
        BigDecimal paye = Money.round((BigDecimal) l.get("paye_final"));
        BigDecimal uif = Money.round((BigDecimal) l.get("uif"));
        BigDecimal fees = Money.round((BigDecimal) l.get("fees"));
        BigDecimal advances = Money.round((BigDecimal) l.get("advances"));
        BigDecimal due = Money.round((BigDecimal) l.get("net_due"));

        // SimplePay's figures were paid: show what it added to (or took from) the pay we counted
        boolean simplePay = l.get("settled_by").equals("SIMPLEPAY");
        BigDecimal added = gross.subtract(earnings.stream().map(Line::amount).reduce(BigDecimal.ZERO, BigDecimal::add));
        if (simplePay && added.signum() != 0) {
            earnings.add(new Line("Added by SimplePay", "Sunday and public-holiday rates, holidays not worked, other pay", added));
        }

        // The deductions, each with what it's for
        List<Line> deductions = new ArrayList<>();
        deductions.add(new Line("Income tax (PAYE)", "Paid to SARS for you", paye));
        deductions.add(new Line("UIF", "Unemployment Insurance Fund, 1% of pay", uif));
        if (fees.signum() > 0) {
            // Say who the fees were paid to: a lender's name, or the employer
            String funders = jdbc.queryForObject("""
                    select string_agg(distinct coalesce(l.name, ?), ' and ') from payout p
                    left join facility f on f.id = p.facility_id left join lender l on l.id = f.lender_id
                    where p.worker_id = ? and p.pay_period = ? and p.status = 'SETTLED' and p.fee > 0""",
                    String.class, e.name(), w.id(), p);
            deductions.add(new Line("Early-pay fees", "Paid to " + funders + " for early payments to your bank", fees));
        }
        BigDecimal other = Money.round((BigDecimal) l.get("other_deductions"));
        if (other.signum() != 0) deductions.add(new Line("Other deductions", "Listed on your SimplePay payslip", other));
        // Total taken off the pay
        BigDecimal totalDeductions = paye.add(uif).add(fees).add(other);

        // Every payment that reached the worker before payday, with a plain name for each kind
        List<PaidOut> paid = jdbc.query("""
                select created_at, kind, product, amount from payout
                where worker_id = ? and pay_period = ? and status = 'SETTLED' order by created_at""",
                (rs, i) -> new PaidOut(Times.instant(rs, "created_at"), switch (rs.getString("kind")) {
                    case "BOUNTY" -> "Open shift, paid in full";
                    case "MILESTONE" -> "Milestone, paid in full";
                    case "ESSENTIAL" -> rs.getString("product");
                    default -> "Early pay to your bank";
                }, Money.round(rs.getBigDecimal("amount"))), w.id(), p);

        // The employer's skills levy on this worker's pay (1%), if the employer pays the levy
        BigDecimal sdl = Money.round((BigDecimal) l.get("run_sdl")).signum() > 0
                ? Money.round(gross.multiply(PayrollService.SDL_RATE)) : Money.ZERO;

        // Total minutes worked, the run's status, and notes printed at the bottom
        int minutes = ((Number) l.get("minutes")).intValue();
        String status = (String) l.get("status");
        List<String> notes = new ArrayList<>();
        if (status.equals("LOCKED")) notes.add("Payroll is closed for the month but payday hasn't happened yet.");
        if (simplePay) {
            notes.add("Your employer's final payroll is done in SimplePay. SimplePay's payslip is the official one.");
        } else {
            notes.add("All hours are paid at the ordinary rate. Mvuzo doesn't calculate overtime, Sunday or public-holiday rates.");
            if (status.equals("LOCKED") && finals.decides(e.id())) notes.add("SimplePay works out the final figures, so these can still change.");
        }

        // Minutes on shifts that started on a Sunday (isodow 7 = Sunday), in South African time
        BigDecimal sunday = jdbc.queryForObject("""
                select coalesce(sum(minutes), 0) from work_session where worker_id = ? and pay_period = ?
                and extract(isodow from started_at at time zone 'Africa/Johannesburg') = 7""", BigDecimal.class, w.id(), p);

        // Fill in the payslip. workerRef = the first 8 characters of the worker's id, as a short reference.
        // Net pay = gross - deductions; total paid = paid early + paid on payday.
        return new Payslip(p, period.atDay(1), period.atEndOfMonth(), status, toInstant(l.get("approved_at")),
                e.name(), e.address(), w.fullName(), w.occupation(), w.id().toString().substring(0, 8).toUpperCase(),
                w.bankName() + " ****" + w.accountLast4(), w.hourlyRate(), hours(minutes),
                sunday.divide(BigDecimal.valueOf(60), 1, RoundingMode.HALF_UP),
                ((Number) ordinary.get("n")).intValue() + ((Number) open.get("n")).intValue(),
                earnings, gross, deductions, totalDeductions, gross.subtract(totalDeductions), paid, advances, due,
                advances.add(due), uif, sdl, yearToDate(w.id(), period), notes);
    }

    /** SARS's tax year runs from 1 March to the end of February. */
    private YearToDate yearToDate(UUID workerId, YearMonth period) {
        // The March that started this tax year (January 2027 belongs to the year that started March 2026)
        YearMonth start = YearMonth.of(period.getMonthValue() >= 3 ? period.getYear() : period.getYear() - 1, 3);
        // Add up the payroll lines from that March to this month
        var t = jdbc.queryForMap("""
                select coalesce(sum(l.gross), 0) as gross, coalesce(sum(l.paye_final), 0) as paye,
                       coalesce(sum(l.uif), 0) as uif
                from payroll_line l join payroll_run r on r.id = l.run_id
                where l.worker_id = ? and r.pay_period between ? and ?""", workerId, start.toString(), period.toString());
        return new YearToDate("March " + start.getYear() + " to February " + (start.getYear() + 1),
                Money.round((BigDecimal) t.get("gross")), Money.round((BigDecimal) t.get("paye")),
                Money.round((BigDecimal) t.get("uif")));
    }

    /** Rand the way the apps show it (en-ZA): R1 234,50 */
    private static String rand(BigDecimal amount) {
        // A comma before the cents and a non-breaking space between thousands
        java.text.DecimalFormatSymbols sym = new java.text.DecimalFormatSymbols();
        sym.setDecimalSeparator(',');
        sym.setGroupingSeparator('\u00a0');
        return "R" + new java.text.DecimalFormat("#,##0.00", sym).format(amount);
    }

    // Minutes as hours with one decimal, such as 450 -> 7.5
    private static BigDecimal hours(int minutes) {
        return BigDecimal.valueOf(minutes).divide(BigDecimal.valueOf(60), 1, RoundingMode.HALF_UP);
    }

    // The database driver can hand back a date in a few forms; turn any of them into an Instant
    private static Instant toInstant(Object value) {
        if (value == null) return null;
        if (value instanceof java.sql.Timestamp t) return t.toInstant();
        if (value instanceof java.time.OffsetDateTime o) return o.toInstant();
        return Instant.parse(value.toString());
    }
}
