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

    public record Line(String label, String detail, BigDecimal amount) {}

    public record PaidOut(Instant at, String label, BigDecimal amount) {}

    public record YearToDate(String taxYear, BigDecimal gross, BigDecimal paye, BigDecimal uif) {}

    public record Payslip(String period, LocalDate from, LocalDate to, String status, Instant approvedAt,
                          String employerName, String employerAddress, String workerName, String occupation,
                          String workerRef, String bank, BigDecimal hourlyRate, BigDecimal hoursWorked,
                          BigDecimal sundayHours, int shifts, List<Line> earnings, BigDecimal gross,
                          List<Line> deductions, BigDecimal totalDeductions, BigDecimal netPay,
                          List<PaidOut> paidBeforePayday, BigDecimal paidBeforePaydayTotal, BigDecimal paidOnPayday,
                          BigDecimal totalPaid, BigDecimal employerUif, BigDecimal employerSdl, YearToDate yearToDate,
                          List<String> notes) {}

    public record Summary(String period, String status, Instant approvedAt, BigDecimal gross, BigDecimal totalPaid) {}

    private final JdbcTemplate jdbc;
    private final Directory directory;

    public PayslipService(JdbcTemplate jdbc, Directory directory) {
        this.jdbc = jdbc;
        this.directory = directory;
    }

    public List<Summary> list(UUID workerId) {
        return jdbc.query("""
                select r.pay_period, r.status, r.approved_at, l.gross, l.net_due + l.advances as paid
                from payroll_line l join payroll_run r on r.id = l.run_id
                where l.worker_id = ? order by r.pay_period desc""", (rs, i) -> new Summary(
                rs.getString("pay_period"), rs.getString("status"), Times.instant(rs, "approved_at"),
                Money.round(rs.getBigDecimal("gross")), Money.round(rs.getBigDecimal("paid"))), workerId);
    }

    public Payslip forWorker(UUID workerId, YearMonth period) {
        return build(directory.worker(workerId), period);
    }

    public Payslip forEmployer(UUID employerId, UUID workerId, YearMonth period) {
        return build(directory.workerOf(employerId, workerId), period);
    }

    private Payslip build(Worker w, YearMonth period) {
        String p = period.toString();
        Map<String, Object> l = jdbc.queryForList("""
                select l.*, r.status, r.approved_at, r.sdl as run_sdl
                from payroll_line l join payroll_run r on r.id = l.run_id
                where l.worker_id = ? and r.pay_period = ? and r.employer_id = ?""", w.id(), p, w.employerId())
                .stream().findFirst().orElseThrow(() -> ApiException.notFound("Payslip for " + p));
        Employer e = directory.employer(w.employerId());

        // Earnings, each with how it was worked out
        List<Line> earnings = new ArrayList<>();
        var ordinary = jdbc.queryForMap("""
                select coalesce(sum(minutes), 0) as minutes, coalesce(sum(gross), 0) as gross, count(*) as n
                from work_session where worker_id = ? and pay_period = ? and open_shift_id is null""", w.id(), p);
        var open = jdbc.queryForMap("""
                select coalesce(sum(minutes), 0) as minutes, coalesce(sum(gross), 0) as gross, count(*) as n
                from work_session where worker_id = ? and pay_period = ? and open_shift_id is not null""", w.id(), p);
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
        var bonus = jdbc.queryForMap("""
                select coalesce(sum(gross), 0) as gross, count(*) as n from extra_earning
                where worker_id = ? and pay_period = ? and kind = 'SHIFT_BONUS'""", w.id(), p);
        if (((Number) bonus.get("n")).longValue() > 0) {
            earnings.add(new Line("Open-shift bonuses", bonus.get("n") + " paid", Money.round((BigDecimal) bonus.get("gross"))));
        }
        jdbc.query("""
                select x.gross, m.name as milestone, pr.name as project from extra_earning x
                join milestone m on m.id = x.ref_id join project pr on pr.id = m.project_id
                where x.worker_id = ? and x.pay_period = ? and x.kind = 'MILESTONE' order by x.created_at""",
                rs -> {
                    earnings.add(new Line("Milestone: " + rs.getString("milestone"), rs.getString("project"),
                            Money.round(rs.getBigDecimal("gross"))));
                }, w.id(), p);

        BigDecimal gross = Money.round((BigDecimal) l.get("gross"));
        BigDecimal paye = Money.round((BigDecimal) l.get("paye_final"));
        BigDecimal uif = Money.round((BigDecimal) l.get("uif"));
        BigDecimal fees = Money.round((BigDecimal) l.get("fees"));
        BigDecimal advances = Money.round((BigDecimal) l.get("advances"));
        BigDecimal due = Money.round((BigDecimal) l.get("net_due"));

        List<Line> deductions = new ArrayList<>();
        deductions.add(new Line("Income tax (PAYE)", "Paid to SARS for you", paye));
        deductions.add(new Line("UIF", "Unemployment Insurance Fund, 1% of pay", uif));
        if (fees.signum() > 0) {
            deductions.add(new Line("Early-pay fees", rand(e.payoutFee()) + " for each early payment to your bank", fees));
        }
        BigDecimal totalDeductions = paye.add(uif).add(fees);

        List<PaidOut> paid = jdbc.query("""
                select created_at, kind, product, amount from payout
                where worker_id = ? and pay_period = ? and status = 'SETTLED' order by created_at""",
                (rs, i) -> new PaidOut(Times.instant(rs, "created_at"), switch (rs.getString("kind")) {
                    case "BOUNTY" -> "Open shift, paid in full";
                    case "MILESTONE" -> "Milestone, paid in full";
                    case "ESSENTIAL" -> rs.getString("product");
                    default -> "Early pay to your bank";
                }, Money.round(rs.getBigDecimal("amount"))), w.id(), p);

        BigDecimal sdl = Money.round((BigDecimal) l.get("run_sdl")).signum() > 0
                ? Money.round(gross.multiply(PayrollService.SDL_RATE)) : Money.ZERO;

        int minutes = ((Number) l.get("minutes")).intValue();
        String status = (String) l.get("status");
        List<String> notes = new ArrayList<>();
        if (status.equals("LOCKED")) notes.add("Payroll is closed for the month but payday hasn't happened yet.");
        notes.add("All hours are paid at the ordinary rate. Mvuzo doesn't calculate overtime, Sunday or public-holiday rates.");

        BigDecimal sunday = jdbc.queryForObject("""
                select coalesce(sum(minutes), 0) from work_session where worker_id = ? and pay_period = ?
                and extract(isodow from started_at at time zone 'Africa/Johannesburg') = 7""", BigDecimal.class, w.id(), p);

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
        YearMonth start = YearMonth.of(period.getMonthValue() >= 3 ? period.getYear() : period.getYear() - 1, 3);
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
        java.text.DecimalFormatSymbols sym = new java.text.DecimalFormatSymbols();
        sym.setDecimalSeparator(',');
        sym.setGroupingSeparator('\u00a0');
        return "R" + new java.text.DecimalFormat("#,##0.00", sym).format(amount);
    }

    private static BigDecimal hours(int minutes) {
        return BigDecimal.valueOf(minutes).divide(BigDecimal.valueOf(60), 1, RoundingMode.HALF_UP);
    }

    private static Instant toInstant(Object value) {
        if (value == null) return null;
        if (value instanceof java.sql.Timestamp t) return t.toInstant();
        if (value instanceof java.time.OffsetDateTime o) return o.toInstant();
        return Instant.parse(value.toString());
    }
}
