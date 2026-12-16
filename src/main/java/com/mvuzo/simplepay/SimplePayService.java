package com.mvuzo.simplepay;

import com.mvuzo.common.ApiException;
import com.mvuzo.common.Money;
import com.mvuzo.common.Times;
import com.mvuzo.employer.Directory;
import com.mvuzo.employer.Directory.Worker;
import com.mvuzo.pay.PublicHolidays;
import com.mvuzo.payroll.PayrollService;
import com.mvuzo.payroll.PayrollService.Line;
import com.mvuzo.simplepay.SimplePayClient.Answer;
import com.mvuzo.simplepay.SimplePayClient.Change;
import com.mvuzo.simplepay.SimplePayClient.Company;
import com.mvuzo.simplepay.SimplePayClient.Employee;
import com.mvuzo.simplepay.SimplePayClient.Figures;
import com.mvuzo.simplepay.SimplePayClient.Slip;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Hands a locked month over to SimplePay, which does the final tax, payslips and SARS files. Mvuzo sends
 * hours, rate, bonuses and what was already paid early, then shows SimplePay's answer next to its own.
 * Finalising stays a click inside SimplePay: their API has no way to do it. Once every payslip is final, approving
 * the month pays SimplePay's figures.
 */
@Service
public class SimplePayService {

    // SimplePay's names for the things we send, all in one place
    static final String HOURLY_PAID = "calc.basic_salary.hourly_paid";
    static final String HOURLY_RATE = "calc.basic_salary.normal_rate_input";
    static final String NORMAL_HOURS = "calc.basic_salary.normal_hours_input";
    static final String EXTRA_PAY = "calc.extra_pay.amount";
    static final String ADVANCE_REPAID = "calc.repayment_of_advance.amount";

    // Dates as people read them, such as "November 2026" and "30 November 2026"
    private static final DateTimeFormatter MONTH = DateTimeFormatter.ofPattern("MMMM yyyy", Locale.ENGLISH);
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("d MMMM yyyy", Locale.ENGLISH);

    // The employer's SimplePay company
    public record Connection(long companyId, String companyName, Instant connectedAt) {}

    // A worker and the SimplePay employee they're matched to (null = not matched yet)
    public record Match(UUID workerId, String workerName, Long employeeId, String employeeName) {}

    // What the Settings tab shows. available = the server has a key and no other employer uses it.
    public record Status(boolean available, Connection connection, List<Match> workers) {}

    // One person to choose from when matching. suggestedFor = the worker with exactly the same name.
    public record Choice(long id, String number, String name, boolean monthly, UUID suggestedFor) {}

    // Mvuzo's figures or SimplePay's figures for one worker's month
    public record Amounts(BigDecimal gross, BigDecimal paye, BigDecimal uif, BigDecimal netPay) {}

    // One worker's month: our figures, SimplePay's (null until read), and the difference in pay
    public record Row(UUID workerId, String workerName, String status, String problem, Instant sentAt,
                      Instant readAt, boolean finalised, Amounts mvuzo, Amounts simplePay, BigDecimal netDifference) {}

    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final SimplePayProperties props;
    private final SimplePayClient client;
    private final Directory directory;
    private final PayrollService payroll;
    private final TransactionTemplate tx;

    public SimplePayService(JdbcTemplate jdbc, Clock clock, SimplePayProperties props, SimplePayClient client,
                            Directory directory, PayrollService payroll, TransactionTemplate tx) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.props = props;
        this.client = client;
        this.directory = directory;
        this.payroll = payroll;
        this.tx = tx;
    }

    // ---------- connecting ----------

    // What the Settings tab shows. Only our own database is read, so the page can refresh as often as it likes.
    public Status status(UUID employerId) {
        Connection mine = connection(employerId);
        boolean taken = mine == null && jdbc.queryForObject("select count(*) from simplepay_connection", Long.class) > 0;
        return new Status(props.ready() && !taken, mine, mine == null ? List.of() : matches(employerId));
    }

    // The SimplePay companies the key may use
    public List<Company> companies(UUID employerId) {
        mustBeAvailable(employerId);
        return client.companies();
    }

    // Tie this employer to one SimplePay company
    public Status connect(UUID employerId, long companyId) {
        mustBeAvailable(employerId);
        // Ask SimplePay for the company, so a made-up number can't be saved
        Company company = client.companies().stream().filter(c -> c.id() == companyId).findFirst()
                .orElseThrow(() -> ApiException.notFound("SimplePay company " + companyId));
        // Changing company means the old matches no longer make sense
        Connection now = connection(employerId);
        if (now != null && now.companyId() != companyId) {
            throw ApiException.conflict("already_connected", "Disconnect " + now.companyName() + " first");
        }
        // If another employer connected a moment ago, this saves nothing
        int saved = jdbc.update("""
                insert into simplepay_connection(employer_id, client_id, client_name, connected_at)
                values (?, ?, ?, ?) on conflict do nothing""", employerId, company.id(), company.name(),
                Times.db(clock.instant()));
        if (saved == 0 && now == null) {
            throw ApiException.conflict("taken", "Another company on this server already uses the SimplePay key");
        }
        return status(employerId);
    }

    // Stop using SimplePay here. Nothing changes at SimplePay, and past results stay on the Payroll tab.
    public Status disconnect(UUID employerId) {
        jdbc.update("delete from simplepay_connection where employer_id = ?", employerId);
        return status(employerId);
    }

    // ---------- matching workers ----------

    // SimplePay's employees, each with the worker who has exactly the same name (if there's only one)
    public List<Choice> employees(UUID employerId) {
        Connection c = mustBeConnected(employerId);
        List<Employee> employees = client.employees(c.companyId());
        // Count every name on both sides: two people with one name can't be told apart, so no suggestion
        Map<String, List<Worker>> workers = new HashMap<>();
        for (Worker w : directory.workers(employerId)) {
            workers.computeIfAbsent(plain(w.fullName()), k -> new ArrayList<>()).add(w);
        }
        Map<String, Integer> seen = new HashMap<>();
        for (Employee e : employees) seen.merge(plain(e.fullName()), 1, Integer::sum);
        return employees.stream().map(e -> {
            String name = plain(e.fullName());
            List<Worker> same = workers.getOrDefault(name, List.of());
            boolean sure = e.monthly() && same.size() == 1 && seen.get(name) == 1;
            return new Choice(e.id(), e.number(), e.fullName(), e.monthly(), sure ? same.get(0).id() : null);
        }).toList();
    }

    // Save the matches the employer confirmed. The whole list is replaced; a worker left out isn't matched.
    public List<Match> match(UUID employerId, Map<UUID, Long> chosen) {
        Connection c = mustBeConnected(employerId);
        // Two workers can't be the same employee
        Set<Long> used = new HashSet<>();
        for (Long id : chosen.values()) {
            if (id == null) throw ApiException.badRequest("missing", "Choose an employee for every worker you send");
            if (!used.add(id)) throw ApiException.unprocessable("same_employee", "Two workers are matched to the same employee");
        }
        // Only people SimplePay really has in this company, and only those paid monthly
        Map<Long, Employee> known = new HashMap<>();
        for (Employee e : client.employees(c.companyId())) known.put(e.id(), e);
        for (Map.Entry<UUID, Long> m : chosen.entrySet()) {
            // Throws if the worker belongs to another employer
            directory.workerOf(employerId, m.getKey());
            Employee e = known.get(m.getValue());
            if (e == null) throw ApiException.notFound("SimplePay employee " + m.getValue());
            if (!e.monthly()) {
                throw ApiException.unprocessable("not_monthly", e.fullName()
                        + " isn't paid monthly in SimplePay. Mvuzo closes payroll once a month.");
            }
        }
        // Replace the old list with the new one in a single step
        tx.executeWithoutResult(t -> {
            jdbc.update("delete from simplepay_worker where employer_id = ?", employerId);
            chosen.forEach((worker, employee) -> jdbc.update("""
                    insert into simplepay_worker(worker_id, employer_id, employee_id, employee_name) values (?, ?, ?, ?)""",
                    worker, employerId, employee, known.get(employee).fullName()));
        });
        return matches(employerId);
    }

    // ---------- a month ----------

    // Our figures next to SimplePay's, from our own database
    public List<Row> month(UUID employerId, YearMonth period) {
        // Nothing to compare until the month is locked
        UUID runId = runId(employerId, period);
        if (runId == null) return List.of();
        Map<UUID, Map<String, Object>> slips = new HashMap<>();
        for (Map<String, Object> s : jdbc.queryForList("select * from simplepay_slip where run_id = ?", runId)) {
            slips.put((UUID) s.get("worker_id"), s);
        }
        List<Row> rows = new ArrayList<>();
        for (Line l : payroll.get(employerId, period).lines()) {
            Map<String, Object> s = slips.get(l.workerId());
            // Once SimplePay's figures were paid, our own are the ones kept aside
            Amounts ours = s == null || s.get("counted_net") == null
                    ? new Amounts(l.gross(), l.payeFinal(), l.uif(), l.netDue())
                    : new Amounts(Money.round((BigDecimal) s.get("counted_gross")), Money.round((BigDecimal) s.get("counted_paye")),
                            Money.round((BigDecimal) s.get("counted_uif")), Money.round((BigDecimal) s.get("counted_net")));
            // Not sent yet
            if (s == null) {
                rows.add(new Row(l.workerId(), l.workerName(), "NOT_SENT", null, null, null, false, ours, null, null));
                continue;
            }
            // Sent: SimplePay's figures are there once they've been read
            Amounts theirs = s.get("net_pay") == null ? null : new Amounts(Money.round((BigDecimal) s.get("gross")),
                    Money.round((BigDecimal) s.get("paye")), Money.round((BigDecimal) s.get("uif")),
                    Money.round((BigDecimal) s.get("net_pay")));
            rows.add(new Row(l.workerId(), l.workerName(), (String) s.get("status"), (String) s.get("problem"),
                    instant(s.get("sent_at")), instant(s.get("read_at")), (Boolean) s.get("finalised"), ours, theirs,
                    theirs == null ? null : theirs.netPay().subtract(ours.netPay())));
        }
        return rows;
    }

    // Send every worker's locked month to SimplePay. Safe to press again: amounts are replaced, never added up.
    public List<Row> send(UUID employerId, YearMonth period) {
        Connection c = mustBeConnected(employerId);
        // A preview can still change, and an approved month is already paid, so only a locked month is sent
        UUID runId = lockedRun(employerId, period);
        Map<UUID, Long> employeeOf = new HashMap<>();
        for (Match m : matches(employerId)) employeeOf.put(m.workerId(), m.employeeId());

        // Work out what to send for each worker, and note anyone who can't be sent
        Map<UUID, String> problems = new LinkedHashMap<>();
        Map<UUID, Long> slipOf = new LinkedHashMap<>();
        Map<UUID, Hours> hoursOf = new HashMap<>();
        List<Change> changes = new ArrayList<>();
        for (Line l : payroll.get(employerId, period).lines()) {
            Long employee = employeeOf.get(l.workerId());
            if (employee == null) {
                problems.put(l.workerId(), "Not matched to a SimplePay employee yet. Match them under Settings.");
                continue;
            }
            // Their ordinary payslip for this month must exist and still be open
            Slip slip = slipFor(employee, period);
            if (slip == null) {
                problems.put(l.workerId(), "SimplePay has no payslip ending " + DAY.format(period.atEndOfMonth()) + " for them.");
                continue;
            }
            if (slip.finalised()) {
                problems.put(l.workerId(), "Their " + MONTH.format(period) + " payslip is already finalised in SimplePay.");
                continue;
            }
            slipOf.put(l.workerId(), slip.id());
            // First their regular settings: paid by the hour, at this rate. Then this month's amounts.
            changes.add(new Change(employee, null, Map.of(HOURLY_PAID, "true",
                    HOURLY_RATE, directory.worker(l.workerId()).hourlyRate().toPlainString())));
            Hours worked = hoursOf(l.workerId(), period);
            hoursOf.put(l.workerId(), worked);
            changes.add(new Change(employee, slip.id(), inputs(l, period, worked)));
        }

        // Send them all in one request and collect what SimplePay refused
        if (!changes.isEmpty()) {
            Map<Long, List<String>> refused = new HashMap<>();
            Set<String> answered = new HashSet<>();
            for (Answer a : client.send(c.companyId(), changes)) {
                answered.add(a.employeeId() + "/" + a.payslipId());
                if (a.problem() != null) refused.computeIfAbsent(a.employeeId(), k -> new ArrayList<>()).add(a.problem());
            }
            for (UUID worker : List.copyOf(slipOf.keySet())) {
                long employee = employeeOf.get(worker);
                // No answer about this payslip counts as not sent
                String why = refused.containsKey(employee) ? "SimplePay refused it: " + String.join(". ", refused.get(employee))
                        : !answered.contains(employee + "/" + slipOf.get(worker)) ? "SimplePay gave no answer for them. Send again."
                        : null;
                // Sundays and public holidays are entered date by date, which the big request can't do
                Hours h = hoursOf.get(worker);
                if (why == null && !(h.sundays().isEmpty() && h.holidays().isEmpty())) {
                    String no = client.sendDays(slipOf.get(worker), h.sundays(), h.holidays());
                    if (no != null) why = "SimplePay refused the Sunday or public-holiday hours: " + no;
                }
                if (why != null) problems.put(worker, why);
            }
        }

        // Save the outcome. Older figures are cleared, because they belong to the earlier amounts.
        Instant now = clock.instant();
        tx.executeWithoutResult(t -> {
            Set<UUID> all = new HashSet<>(slipOf.keySet());
            all.addAll(problems.keySet());
            for (UUID worker : all) {
                String problem = problems.get(worker);
                jdbc.update("""
                        insert into simplepay_slip(run_id, worker_id, payslip_id, status, problem, sent_at)
                        values (?, ?, ?, ?, ?, ?)
                        on conflict (run_id, worker_id) do update set payslip_id = excluded.payslip_id,
                            status = excluded.status, problem = excluded.problem, sent_at = excluded.sent_at,
                            gross = null, paye = null, uif = null, net_pay = null, early_pay = null,
                            employer_uif = null, sdl = null, employer_other = null, finalised = false, read_at = null
                        -- a payslip that went through and was finalised since then keeps its figures
                        where not (simplepay_slip.status = 'SENT' and excluded.status = 'FAILED')""",
                        runId, worker, slipOf.get(worker), problem == null ? "SENT" : "FAILED", problem, Times.db(now));
            }
        });
        return month(employerId, period);
    }

    // Fetch SimplePay's figures for everyone who was sent
    public List<Row> read(UUID employerId, YearMonth period) {
        mustBeConnected(employerId);
        UUID runId = lockedRun(employerId, period);
        Map<UUID, Long> employeeOf = new HashMap<>();
        for (Match m : matches(employerId)) employeeOf.put(m.workerId(), m.employeeId());
        for (Map<String, Object> s : jdbc.queryForList("""
                select worker_id, payslip_id from simplepay_slip where run_id = ? and status = 'SENT'""", runId)) {
            UUID worker = (UUID) s.get("worker_id");
            long payslipId = ((Number) s.get("payslip_id")).longValue();
            Long employee = employeeOf.get(worker);
            if (employee == null) {
                notFinal(runId, worker);
                continue;
            }
            // Open the payslip first: that is what makes SimplePay work out its new figures
            Figures f = client.figures(payslipId);
            // Skip one it is still busy with, or that's gone; pressing the button again picks it up
            Slip slip = client.payslips(employee).stream().filter(p -> p.id() == payslipId).findFirst().orElse(null);
            if (slip == null || slip.working()) {
                notFinal(runId, worker);
                continue;
            }
            jdbc.update("""
                    update simplepay_slip set gross = ?, paye = ?, uif = ?, net_pay = ?, early_pay = ?,
                        employer_uif = ?, sdl = ?, employer_other = ?, finalised = ?, read_at = ?
                    where run_id = ? and worker_id = ? and payslip_id = ?""", f.gross(), f.paye(), f.uif(), f.netPay(),
                    f.earlyPay(), f.employerUif(), f.sdl(), f.employerOther(), slip.finalised(), Times.db(clock.instant()), runId, worker, payslipId);
        }
        return month(employerId, period);
    }

    // Approve a locked month. With SimplePay connected, its latest figures are fetched first, so a payslip that was
    // reopened or changed since the last look can't be paid on old figures.
    public PayrollService.Run approve(UUID employerId, YearMonth period) {
        if (connection(employerId) != null && payroll.get(employerId, period).status().equals("LOCKED")) {
            read(employerId, period);
        }
        return payroll.approve(employerId, period);
    }

    // Forget that a payslip was final, because SimplePay no longer says so
    private void notFinal(UUID runId, UUID worker) {
        jdbc.update("update simplepay_slip set finalised = false where run_id = ? and worker_id = ?", runId, worker);
    }

    // The month's run, which must be locked and not approved yet
    private UUID lockedRun(UUID employerId, YearMonth period) {
        String status = payroll.get(employerId, period).status();
        if (status.equals("OPEN")) {
            throw ApiException.unprocessable("not_locked", "Lock payroll for " + period + " first");
        }
        if (status.equals("APPROVED")) {
            throw ApiException.conflict("already_approved", "Payroll for " + period + " is already approved and paid");
        }
        return runId(employerId, period);
    }

    // A worker's hours for the month: ordinary days together, Sundays and public holidays by date
    private record Hours(String normal, Map<LocalDate, String> sundays, Map<LocalDate, String> holidays) {}

    private Hours hoursOf(UUID workerId, YearMonth period) {
        Set<LocalDate> publicHolidays = PublicHolidays.of(period.getYear(), props.declaredHolidays());
        Map<LocalDate, String> sundays = new TreeMap<>(), holidays = new TreeMap<>();
        BigDecimal normal = BigDecimal.ZERO;
        // Minutes per day; a shift counts for the day it started on, in South African time
        for (Map<String, Object> d : jdbc.queryForList("""
                select (started_at at time zone 'Africa/Johannesburg')::date as day, sum(minutes) as minutes
                from work_session where worker_id = ? and pay_period = ? group by 1""", workerId, period.toString())) {
            LocalDate day = ((java.sql.Date) d.get("day")).toLocalDate();
            BigDecimal minutes = BigDecimal.valueOf(((Number) d.get("minutes")).longValue());
            // A public holiday that falls on a Sunday is entered as a Sunday
            if (day.getDayOfWeek() == DayOfWeek.SUNDAY) sundays.put(day, hours(minutes));
            else if (publicHolidays.contains(day)) holidays.put(day, hours(minutes));
            else normal = normal.add(minutes);
        }
        return new Hours(hours(normal), sundays, holidays);
    }

    // What goes on one worker's payslip
    private Map<String, String> inputs(Line l, YearMonth period, Hours worked) {
        // Open-shift bonuses and milestones
        BigDecimal extras = jdbc.queryForObject("""
                select coalesce(sum(gross), 0) from extra_earning where worker_id = ? and pay_period = ?""",
                BigDecimal.class, l.workerId(), period.toString());
        Map<String, String> in = new LinkedHashMap<>();
        // Always sent, even when 0, because 0 is an answer too
        in.put(NORMAL_HOURS, worked.normal());
        // SimplePay adds an item to the payslip for these, so leave them out when there's nothing
        if (extras.signum() > 0) in.put(EXTRA_PAY, Money.round(extras).toPlainString());
        // Everything the worker already got before payday, fees included
        BigDecimal early = l.advances().add(l.fees());
        if (early.signum() > 0) in.put(ADVANCE_REPAID, Money.round(early).toPlainString());
        return in;
    }

    // The employee's ordinary payslip that ends on the last day of the month, or null
    private Slip slipFor(long employeeId, YearMonth period) {
        LocalDate end = period.atEndOfMonth();
        return client.payslips(employeeId).stream().filter(s -> !s.special() && s.date().equals(end)).findFirst().orElse(null);
    }

    // ---------- small helpers ----------

    // Minutes as hours with 4 decimals, so 20 minutes doesn't lose cents
    private static String hours(BigDecimal minutes) {
        return minutes.divide(BigDecimal.valueOf(60), 4, RoundingMode.HALF_UP).toPlainString();
    }

    // A name in lower case with single spaces, for comparing
    private static String plain(String name) {
        return name.trim().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
    }

    private Connection connection(UUID employerId) {
        return jdbc.query("select * from simplepay_connection where employer_id = ?", (rs, i) -> new Connection(
                rs.getLong("client_id"), rs.getString("client_name"), Times.instant(rs, "connected_at")), employerId)
                .stream().findFirst().orElse(null);
    }

    // Every worker of this employer, with their match if they have one
    private List<Match> matches(UUID employerId) {
        return jdbc.query("""
                select w.id, w.full_name, s.employee_id, s.employee_name
                from worker w left join simplepay_worker s on s.worker_id = w.id
                where w.employer_id = ? order by w.full_name""", (rs, i) -> new Match(rs.getObject("id", UUID.class),
                rs.getString("full_name"), rs.getObject("employee_id", Long.class), rs.getString("employee_name")), employerId);
    }

    private UUID runId(UUID employerId, YearMonth period) {
        return jdbc.queryForList("select id from payroll_run where employer_id = ? and pay_period = ?", UUID.class,
                employerId, period.toString()).stream().findFirst().orElse(null);
    }

    private void mustBeAvailable(UUID employerId) {
        if (!props.ready()) throw ApiException.unprocessable("simplepay_off", "This server has no SimplePay key");
        if (!status(employerId).available()) {
            throw ApiException.conflict("taken", "Another company on this server already uses the SimplePay key");
        }
    }

    private Connection mustBeConnected(UUID employerId) {
        Connection c = connection(employerId);
        if (c == null) throw ApiException.unprocessable("not_connected", "Connect SimplePay under Settings first");
        return c;
    }

    private static Instant instant(Object value) {
        return value == null ? null : ((java.sql.Timestamp) value).toInstant();
    }
}
