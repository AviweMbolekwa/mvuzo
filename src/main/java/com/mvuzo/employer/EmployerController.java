package com.mvuzo.employer;

import com.mvuzo.auth.AuthFilter;
import com.mvuzo.common.Money;
import com.mvuzo.common.Times;
import com.mvuzo.ledger.Ledger;
import com.mvuzo.payout.PayoutService;
import com.mvuzo.payroll.PayrollService;
import com.mvuzo.simplepay.SimplePayService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Past;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** What the employer's web dashboard calls. */
// Every address here starts with /api/employer, so AuthFilter has already checked the employer key
// and put the employer's id on the request for us
@RestController
@RequestMapping("/api/employer")
public class EmployerController {

    // What the dashboard sends to add a worker. The @ rules are checked automatically:
    // @Positive = more than 0, @Past = a date before today, @Pattern \d{4} = exactly 4 digits
    public record NewWorker(@NotBlank String fullName, String occupation, @NotNull @Positive BigDecimal hourlyRate,
                            @Positive BigDecimal expectedMonthlyHours, @NotNull @Past LocalDate dateOfBirth,
                            @NotBlank String bankName, @NotNull @Pattern(regexp = "\\d{4}") String accountLast4) {}

    // What the dashboard sends to add a site: a name, a GPS point and a radius of 20 to 2000 metres
    public record NewSite(@NotBlank String name, @NotNull @DecimalMin("-90") @DecimalMax("90") Double lat,
                          @NotNull @DecimalMin("-180") @DecimalMax("180") Double lng,
                          @NotNull @Min(20) @Max(2000) Integer radiusM) {}

    private final Directory directory;
    private final PayoutService payouts;
    private final PayrollService payroll;
    private final SimplePayService simplePay;
    private final Ledger ledger;
    private final JdbcTemplate jdbc;
    private final Clock clock;

    public EmployerController(Directory directory, PayoutService payouts, PayrollService payroll,
                              SimplePayService simplePay, Ledger ledger,
                              JdbcTemplate jdbc, Clock clock) {
        this.directory = directory;
        this.payouts = payouts;
        this.payroll = payroll;
        this.simplePay = simplePay;
        this.ledger = ledger;
        this.jdbc = jdbc;
        this.clock = clock;
    }

    // Everything the dashboard's Overview tab shows, in one answer
    @GetMapping("/dashboard")
    Map<String, Object> dashboard(@RequestAttribute(AuthFilter.EMPLOYER_ID) UUID employerId) {
        // Build the answer one part at a time
        Directory.Employer employer = directory.employer(employerId);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("employer", employer);
        // This month and last month, such as "2026-12" and "2026-11"
        body.put("period", Times.period(clock.instant()).toString());
        body.put("previousPeriod", Times.period(clock.instant()).minusMonths(1).toString());
        body.put("sites", directory.sites(employerId));
        // Who's clocked in right now, where, and since when
        body.put("onSite", jdbc.queryForList("""
                select w.full_name as "worker", st.name as "site", s.started_at as "since"
                from work_session s join worker w on w.id = s.worker_id join site st on st.id = s.site_id
                where w.employer_id = ? and s.ended_at is null order by s.started_at""", employerId));

        // One row per worker: hours this month and their pay balance
        List<Map<String, Object>> workers = new ArrayList<>();
        for (Directory.Worker w : directory.workers(employerId)) {
            PayoutService.Balance b = payouts.balance(w.id());
            // Minutes worked this month
            Integer minutes = jdbc.queryForObject(
                    "select coalesce(sum(minutes), 0) from work_session where worker_id = ? and pay_period = ?",
                    Integer.class, w.id(), b.period());
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", w.id());
            row.put("name", w.fullName());
            row.put("hourlyRate", w.hourlyRate());
            row.put("active", w.active());
            // Minutes as hours with one decimal
            row.put("hours", BigDecimal.valueOf(minutes == null ? 0 : minutes).divide(BigDecimal.valueOf(60), 1,
                    java.math.RoundingMode.HALF_UP));
            row.put("balance", b);
            workers.add(row);
        }
        body.put("workers", workers);

        // The last 25 clock-in and clock-out attempts, refused ones included
        body.put("activity", jdbc.queryForList("""
                select e.occurred_at as "at", w.full_name as "worker", st.name as "site", e.kind as "kind",
                       e.accepted as "accepted", e.reject_reason as "reason", round(e.distance_m) as "distanceM"
                from clock_event e join worker w on w.id = e.worker_id join site st on st.id = e.site_id
                where w.employer_id = ? order by e.occurred_at desc limit 25""", employerId));
        // The last 15 payouts, each with the worker's name
        body.put("payouts", payouts.forEmployer(employerId, 15).stream().map(p -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("payout", p);
            m.put("worker", directory.worker(p.workerId()).fullName());
            return m;
        }).toList());
        // Whether the ledger balances: the sum of everything must be exactly 0
        BigDecimal total = ledger.grandTotal();
        body.put("ledger", Map.of("grandTotal", total, "balanced", total.signum() == 0));
        return body;
    }

    // What the Settings tab sends: the early-pay rules, the skills levy, and the address for payslips.
    // advanceLimitPct is between 0 and 1 (0.5 = 50%).
    public record Settings(@NotNull @DecimalMin("0") @DecimalMax("1") BigDecimal advanceLimitPct,
                           @NotNull @DecimalMin("0") @DecimalMax("100") BigDecimal payoutFee,
                           @NotNull @DecimalMin("1") BigDecimal minPayout, boolean sdlLiable, String address) {}

    // Save the settings
    @PostMapping("/settings")
    Directory.Employer settings(@RequestAttribute(AuthFilter.EMPLOYER_ID) UUID employerId,
                                @Valid @RequestBody Settings req) {
        directory.updateSettings(employerId, req.advanceLimitPct(), Money.round(req.payoutFee()),
                Money.round(req.minPayout()), req.sdlLiable());
        // The address is only changed when one was sent
        return req.address() == null ? directory.employer(employerId) : directory.updateAddress(employerId, req.address());
    }

    // All the employer's workers
    @GetMapping("/workers")
    List<Directory.Worker> workers(@RequestAttribute(AuthFilter.EMPLOYER_ID) UUID employerId) {
        return directory.workers(employerId);
    }

    // Make a new app link for a worker (for a lost or new phone)
    @PostMapping("/workers/{id}/reset-token")
    Map<String, Object> resetToken(@RequestAttribute(AuthFilter.EMPLOYER_ID) UUID employerId, @PathVariable UUID id) {
        return Map.of("token", directory.resetWorkerToken(employerId, id),
                "note", "The old link stopped working. Send the worker this new one.");
    }

    // Switch a worker off or back on
    @PostMapping("/workers/{id}/active")
    Directory.Worker setActive(@RequestAttribute(AuthFilter.EMPLOYER_ID) UUID employerId, @PathVariable UUID id,
                               @RequestBody Map<String, Boolean> body) {
        return directory.setActive(employerId, id, Boolean.TRUE.equals(body.get("active")));
    }

    // Add a worker. If no usual monthly hours are given, assume 160.
    @PostMapping("/workers")
    @ResponseStatus(HttpStatus.CREATED)
    Map<String, Object> addWorker(@RequestAttribute(AuthFilter.EMPLOYER_ID) UUID employerId,
                                  @Valid @RequestBody NewWorker req) {
        var created = directory.createWorker(employerId, req.fullName().trim(), req.occupation(), Money.round(req.hourlyRate()),
                req.expectedMonthlyHours() == null ? new BigDecimal("160") : req.expectedMonthlyHours(),
                req.dateOfBirth(), req.bankName().trim(), req.accountLast4());
        // The token is only ever shown here, once
        return Map.of("worker", created.value(), "token", created.secret(),
                "note", "Give this token to the worker's app now. It is not shown again.");
    }

    // Add a work site
    @PostMapping("/sites")
    @ResponseStatus(HttpStatus.CREATED)
    Directory.Site addSite(@RequestAttribute(AuthFilter.EMPLOYER_ID) UUID employerId,
                           @Valid @RequestBody NewSite req) {
        return directory.createSite(employerId, req.name().trim(), req.lat(), req.lng(), req.radiusM());
    }

    // The payroll for one month, such as /payroll/2026-11
    @GetMapping("/payroll/{period}")
    PayrollService.Run payroll(@RequestAttribute(AuthFilter.EMPLOYER_ID) UUID employerId, @PathVariable String period) {
        return payroll.get(employerId, Times.parsePeriod(period));
    }

    // Close a month: no more shifts or fixes can be added to it
    @PostMapping("/payroll/{period}/lock")
    PayrollService.Run lock(@RequestAttribute(AuthFilter.EMPLOYER_ID) UUID employerId, @PathVariable String period) {
        return payroll.lock(employerId, Times.parsePeriod(period));
    }

    // Approve a locked month: the remaining pay is due on payday
    @PostMapping("/payroll/{period}/approve")
    PayrollService.Run approve(@RequestAttribute(AuthFilter.EMPLOYER_ID) UUID employerId, @PathVariable String period) {
        return simplePay.approve(employerId, Times.parsePeriod(period));
    }

    // Download the month's salary payments as a CSV file to upload to the bank
    @GetMapping("/payroll/{period}/bank-file")
    ResponseEntity<String> bankFile(@RequestAttribute(AuthFilter.EMPLOYER_ID) UUID employerId,
                                    @PathVariable String period) {
        var p = Times.parsePeriod(period);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"mvuzo-salaries-" + p + ".csv\"")
                .contentType(new MediaType("text", "csv"))
                .body(payroll.bankFile(employerId, p));
    }

    // The employer's accounts and their balances
    @GetMapping("/ledger")
    Map<String, Object> ledger(@RequestAttribute(AuthFilter.EMPLOYER_ID) UUID employerId) {
        BigDecimal total = ledger.grandTotal();
        return Map.of("accounts", ledger.trialBalance(employerId), "grandTotal", total,
                "balanced", total.signum() == 0, "asOf", Instant.now(clock));
    }
}
