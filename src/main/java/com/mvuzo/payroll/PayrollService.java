package com.mvuzo.payroll;

import static com.mvuzo.ledger.Ledger.credit;
import static com.mvuzo.ledger.Ledger.debit;

import com.mvuzo.common.ApiException;
import com.mvuzo.common.Money;
import com.mvuzo.common.Times;
import com.mvuzo.employer.Directory;
import com.mvuzo.employer.Directory.Worker;
import com.mvuzo.ledger.Ledger;
import com.mvuzo.ledger.Ledger.Kind;
import com.mvuzo.pay.PayCalculator;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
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
@Service
public class PayrollService {

    public record Line(UUID workerId, String workerName, String bankName, String accountLast4, int minutes,
                       BigDecimal gross, BigDecimal payeEstimated, BigDecimal payeFinal, BigDecimal payeAdjustment,
                       BigDecimal uif, BigDecimal netAccrued, BigDecimal advances, BigDecimal fees,
                       BigDecimal netDue) {}

    public record Run(String period, String status, Instant lockedAt, Instant approvedAt, List<Line> lines,
                      Totals totals, List<String> blockers) {}

    public record Totals(BigDecimal gross, BigDecimal paye, BigDecimal uif, BigDecimal advances, BigDecimal fees,
                         BigDecimal netDue) {}

    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final Directory directory;
    private final PayCalculator pay;
    private final Ledger ledger;

    public PayrollService(JdbcTemplate jdbc, Clock clock, Directory directory, PayCalculator pay, Ledger ledger) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.directory = directory;
        this.pay = pay;
        this.ledger = ledger;
    }

    /** The saved run if the month is locked, otherwise a live preview. */
    public Run get(UUID employerId, YearMonth period) {
        RunRow row = runRow(employerId, period);
        if (row == null) {
            List<Line> lines = compute(employerId, period);
            return new Run(period.toString(), "OPEN", null, null, lines, totals(lines), blockers(employerId, period));
        }
        List<Line> lines = savedLines(row.id());
        return new Run(period.toString(), row.status(), row.lockedAt(), row.approvedAt(), lines, totals(lines), List.of());
    }

    @Transactional
    public Run lock(UUID employerId, YearMonth period) {
        jdbc.queryForObject("select id from employer where id = ? for update", UUID.class, employerId);
        if (runRow(employerId, period) != null) {
            throw ApiException.conflict("already_locked", "Payroll for " + period + " is already locked");
        }
        List<String> blockers = blockers(employerId, period);
        if (!blockers.isEmpty()) {
            throw ApiException.unprocessable("cannot_lock", String.join(" ", blockers));
        }
        List<Line> lines = compute(employerId, period);
        UUID runId = jdbc.queryForObject("""
                insert into payroll_run(employer_id, pay_period, status, locked_at)
                values (?, ?, 'LOCKED', ?) returning id""", UUID.class,
                employerId, period.toString(), Times.db(clock.instant()));
        for (Line l : lines) {
            jdbc.update("""
                    insert into payroll_line(run_id, worker_id, minutes, gross, paye_estimated, paye_final,
                        paye_adjustment, uif, net_accrued, advances, fees, net_due)
                    values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                    runId, l.workerId(), l.minutes(), l.gross(), l.payeEstimated(), l.payeFinal(),
                    l.payeAdjustment(), l.uif(), l.netAccrued(), l.advances(), l.fees(), l.netDue());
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

    @Transactional
    public Run approve(UUID employerId, YearMonth period) {
        RunRow row = jdbc.query("select * from payroll_run where employer_id = ? and pay_period = ? for update",
                (rs, i) -> new RunRow(rs.getObject("id", UUID.class), rs.getString("status"),
                        Times.instant(rs, "locked_at"), Times.instant(rs, "approved_at")),
                employerId, period.toString()).stream().findFirst().orElse(null);
        if (row == null) {
            throw ApiException.unprocessable("not_locked", "Lock payroll for " + period + " before approving it");
        }
        if (!row.status().equals("LOCKED")) {
            throw ApiException.conflict("already_approved", "Payroll for " + period + " is already approved");
        }
        for (Line l : savedLines(row.id())) {
            if (l.netDue().signum() > 0) {
                ledger.post("PAYDAY_SETTLED", row.id(), l.workerName() + " salary for " + period, List.of(
                        debit(Ledger.wagesPayable(l.workerId()), Kind.LIABILITY, l.netDue()),
                        credit(Ledger.employerBank(employerId), Kind.ASSET, l.netDue())));
            }
        }
        jdbc.update("update payroll_run set status = 'APPROVED', approved_at = ? where id = ?",
                Times.db(clock.instant()), row.id());
        return get(employerId, period);
    }

    /** A plain CSV of payments. A real launch would output the bank's own bulk-payment format. */
    public String bankFile(UUID employerId, YearMonth period) {
        RunRow row = runRow(employerId, period);
        if (row == null || !row.status().equals("APPROVED")) {
            throw ApiException.unprocessable("not_approved", "Approve payroll for " + period + " first");
        }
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

    List<String> blockers(UUID employerId, YearMonth period) {
        List<String> blockers = new ArrayList<>();
        if (!period.isBefore(Times.period(clock.instant()))) {
            blockers.add(period + " has not ended yet.");
        }
        List<String> open = jdbc.queryForList("""
                select w.full_name from work_session s join worker w on w.id = s.worker_id
                where w.employer_id = ? and s.ended_at is null and s.started_at < ?
                order by w.full_name""", String.class, employerId,
                Times.db(period.plusMonths(1).atDay(1).atStartOfDay(Times.SA).toInstant()));
        if (!open.isEmpty()) {
            blockers.add("Still clocked in from that month: " + String.join(", ", open) + ".");
        }
        Long pending = jdbc.queryForObject("""
                select count(*) from payout p join worker w on w.id = p.worker_id
                where w.employer_id = ? and p.pay_period = ? and p.status = 'PENDING'""",
                Long.class, employerId, period.toString());
        if (pending != null && pending > 0) {
            blockers.add(pending + " early payout(s) are still being processed.");
        }
        return blockers;
    }

    List<Line> compute(UUID employerId, YearMonth period) {
        String p = period.toString();
        List<Line> lines = new ArrayList<>();
        for (Worker w : directory.workers(employerId)) {
            var s = jdbc.queryForMap("""
                    select coalesce(sum(minutes), 0) as minutes, coalesce(sum(gross), 0) as gross,
                           coalesce(sum(paye), 0) as paye, coalesce(sum(uif), 0) as uif, coalesce(sum(net), 0) as net,
                           count(*) as shifts
                    from work_session where worker_id = ? and pay_period = ?""", w.id(), p);
            var a = jdbc.queryForMap("""
                    select coalesce(sum(amount), 0) as advances, coalesce(sum(fee), 0) as fees, count(*) as payouts
                    from payout where worker_id = ? and pay_period = ? and status = 'SETTLED'""", w.id(), p);
            if (((Number) s.get("shifts")).longValue() == 0 && ((Number) a.get("payouts")).longValue() == 0) {
                continue;
            }
            BigDecimal gross = Money.round((BigDecimal) s.get("gross"));
            BigDecimal payeEst = Money.round((BigDecimal) s.get("paye"));
            BigDecimal net = Money.round((BigDecimal) s.get("net"));
            BigDecimal advances = Money.round((BigDecimal) a.get("advances"));
            BigDecimal fees = Money.round((BigDecimal) a.get("fees"));
            BigDecimal payeFinal = pay.monthlyPaye(gross, w.dateOfBirth());
            BigDecimal adj = payeFinal.subtract(payeEst);
            BigDecimal due = net.subtract(adj).subtract(advances).subtract(fees);
            lines.add(new Line(w.id(), w.fullName(), w.bankName(), w.accountLast4(),
                    ((Number) s.get("minutes")).intValue(), gross, payeEst, payeFinal, adj,
                    Money.round((BigDecimal) s.get("uif")), net, advances, fees, due));
        }
        return lines;
    }

    private List<Line> savedLines(UUID runId) {
        return jdbc.query("""
                select l.*, w.full_name, w.bank_name, w.account_last4
                from payroll_line l join worker w on w.id = l.worker_id
                where l.run_id = ? order by w.full_name""", (rs, i) -> new Line(
                rs.getObject("worker_id", UUID.class), rs.getString("full_name"), rs.getString("bank_name"),
                rs.getString("account_last4"), rs.getInt("minutes"), rs.getBigDecimal("gross"),
                rs.getBigDecimal("paye_estimated"), rs.getBigDecimal("paye_final"),
                rs.getBigDecimal("paye_adjustment"), rs.getBigDecimal("uif"), rs.getBigDecimal("net_accrued"),
                rs.getBigDecimal("advances"), rs.getBigDecimal("fees"), rs.getBigDecimal("net_due")), runId);
    }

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

    private record RunRow(UUID id, String status, Instant lockedAt, Instant approvedAt) {}

    private RunRow runRow(UUID employerId, YearMonth period) {
        return jdbc.query("select * from payroll_run where employer_id = ? and pay_period = ?",
                (rs, i) -> new RunRow(rs.getObject("id", UUID.class), rs.getString("status"),
                        Times.instant(rs, "locked_at"), Times.instant(rs, "approved_at")),
                employerId, period.toString()).stream().findFirst().orElse(null);
    }

    private static String csvField(String value) {
        String v = value.startsWith("=") || value.startsWith("+") || value.startsWith("-") || value.startsWith("@")
                ? "'" + value : value;
        return v.contains(",") || v.contains("\"") ? "\"" + v.replace("\"", "\"\"") + "\"" : v;
    }
}
