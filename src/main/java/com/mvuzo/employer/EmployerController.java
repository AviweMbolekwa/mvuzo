package com.mvuzo.employer;

import com.mvuzo.auth.AuthFilter;
import com.mvuzo.common.Money;
import com.mvuzo.common.Times;
import com.mvuzo.ledger.Ledger;
import com.mvuzo.payout.PayoutService;
import com.mvuzo.payroll.PayrollService;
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
@RestController
@RequestMapping("/api/employer")
public class EmployerController {

    public record NewWorker(@NotBlank String fullName, String occupation, @NotNull @Positive BigDecimal hourlyRate,
                            @Positive BigDecimal expectedMonthlyHours, @NotNull @Past LocalDate dateOfBirth,
                            @NotBlank String bankName, @NotNull @Pattern(regexp = "\\d{4}") String accountLast4) {}

    public record NewSite(@NotBlank String name, @NotNull @DecimalMin("-90") @DecimalMax("90") Double lat,
                          @NotNull @DecimalMin("-180") @DecimalMax("180") Double lng,
                          @NotNull @Min(20) @Max(2000) Integer radiusM) {}

    private final Directory directory;
    private final PayoutService payouts;
    private final PayrollService payroll;
    private final Ledger ledger;
    private final JdbcTemplate jdbc;
    private final Clock clock;

    public EmployerController(Directory directory, PayoutService payouts, PayrollService payroll, Ledger ledger,
                              JdbcTemplate jdbc, Clock clock) {
        this.directory = directory;
        this.payouts = payouts;
        this.payroll = payroll;
        this.ledger = ledger;
        this.jdbc = jdbc;
        this.clock = clock;
    }

    @GetMapping("/dashboard")
    Map<String, Object> dashboard(@RequestAttribute(AuthFilter.EMPLOYER_ID) UUID employerId) {
        Directory.Employer employer = directory.employer(employerId);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("employer", employer);
        body.put("period", Times.period(clock.instant()).toString());
        body.put("previousPeriod", Times.period(clock.instant()).minusMonths(1).toString());
        body.put("sites", directory.sites(employerId));
        body.put("onSite", jdbc.queryForList("""
                select w.full_name as "worker", st.name as "site", s.started_at as "since"
                from work_session s join worker w on w.id = s.worker_id join site st on st.id = s.site_id
                where w.employer_id = ? and s.ended_at is null order by s.started_at""", employerId));

        List<Map<String, Object>> workers = new ArrayList<>();
        for (Directory.Worker w : directory.workers(employerId)) {
            PayoutService.Balance b = payouts.balance(w.id());
            Integer minutes = jdbc.queryForObject(
                    "select coalesce(sum(minutes), 0) from work_session where worker_id = ? and pay_period = ?",
                    Integer.class, w.id(), b.period());
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", w.id());
            row.put("name", w.fullName());
            row.put("hourlyRate", w.hourlyRate());
            row.put("active", w.active());
            row.put("hours", BigDecimal.valueOf(minutes == null ? 0 : minutes).divide(BigDecimal.valueOf(60), 1,
                    java.math.RoundingMode.HALF_UP));
            row.put("balance", b);
            workers.add(row);
        }
        body.put("workers", workers);

        body.put("activity", jdbc.queryForList("""
                select e.occurred_at as "at", w.full_name as "worker", st.name as "site", e.kind as "kind",
                       e.accepted as "accepted", e.reject_reason as "reason", round(e.distance_m) as "distanceM"
                from clock_event e join worker w on w.id = e.worker_id join site st on st.id = e.site_id
                where w.employer_id = ? order by e.occurred_at desc limit 25""", employerId));
        body.put("payouts", payouts.forEmployer(employerId, 15).stream().map(p -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("payout", p);
            m.put("worker", directory.worker(p.workerId()).fullName());
            return m;
        }).toList());
        BigDecimal total = ledger.grandTotal();
        body.put("ledger", Map.of("grandTotal", total, "balanced", total.signum() == 0));
        return body;
    }

    public record Settings(@NotNull @DecimalMin("0") @DecimalMax("1") BigDecimal advanceLimitPct,
                           @NotNull @DecimalMin("0") @DecimalMax("100") BigDecimal payoutFee,
                           @NotNull @DecimalMin("1") BigDecimal minPayout, boolean sdlLiable, String address) {}

    @PostMapping("/settings")
    Directory.Employer settings(@RequestAttribute(AuthFilter.EMPLOYER_ID) UUID employerId,
                                @Valid @RequestBody Settings req) {
        directory.updateSettings(employerId, req.advanceLimitPct(), Money.round(req.payoutFee()),
                Money.round(req.minPayout()), req.sdlLiable());
        return req.address() == null ? directory.employer(employerId) : directory.updateAddress(employerId, req.address());
    }

    @GetMapping("/workers")
    List<Directory.Worker> workers(@RequestAttribute(AuthFilter.EMPLOYER_ID) UUID employerId) {
        return directory.workers(employerId);
    }

    @PostMapping("/workers/{id}/reset-token")
    Map<String, Object> resetToken(@RequestAttribute(AuthFilter.EMPLOYER_ID) UUID employerId, @PathVariable UUID id) {
        return Map.of("token", directory.resetWorkerToken(employerId, id),
                "note", "The old link stopped working. Send the worker this new one.");
    }

    @PostMapping("/workers/{id}/active")
    Directory.Worker setActive(@RequestAttribute(AuthFilter.EMPLOYER_ID) UUID employerId, @PathVariable UUID id,
                               @RequestBody Map<String, Boolean> body) {
        return directory.setActive(employerId, id, Boolean.TRUE.equals(body.get("active")));
    }

    @PostMapping("/workers")
    @ResponseStatus(HttpStatus.CREATED)
    Map<String, Object> addWorker(@RequestAttribute(AuthFilter.EMPLOYER_ID) UUID employerId,
                                  @Valid @RequestBody NewWorker req) {
        var created = directory.createWorker(employerId, req.fullName().trim(), req.occupation(), Money.round(req.hourlyRate()),
                req.expectedMonthlyHours() == null ? new BigDecimal("160") : req.expectedMonthlyHours(),
                req.dateOfBirth(), req.bankName().trim(), req.accountLast4());
        return Map.of("worker", created.value(), "token", created.secret(),
                "note", "Give this token to the worker's app now. It is not shown again.");
    }

    @PostMapping("/sites")
    @ResponseStatus(HttpStatus.CREATED)
    Directory.Site addSite(@RequestAttribute(AuthFilter.EMPLOYER_ID) UUID employerId,
                           @Valid @RequestBody NewSite req) {
        return directory.createSite(employerId, req.name().trim(), req.lat(), req.lng(), req.radiusM());
    }

    @GetMapping("/payroll/{period}")
    PayrollService.Run payroll(@RequestAttribute(AuthFilter.EMPLOYER_ID) UUID employerId, @PathVariable String period) {
        return payroll.get(employerId, Times.parsePeriod(period));
    }

    @PostMapping("/payroll/{period}/lock")
    PayrollService.Run lock(@RequestAttribute(AuthFilter.EMPLOYER_ID) UUID employerId, @PathVariable String period) {
        return payroll.lock(employerId, Times.parsePeriod(period));
    }

    @PostMapping("/payroll/{period}/approve")
    PayrollService.Run approve(@RequestAttribute(AuthFilter.EMPLOYER_ID) UUID employerId, @PathVariable String period) {
        return payroll.approve(employerId, Times.parsePeriod(period));
    }

    @GetMapping("/payroll/{period}/bank-file")
    ResponseEntity<String> bankFile(@RequestAttribute(AuthFilter.EMPLOYER_ID) UUID employerId,
                                    @PathVariable String period) {
        var p = Times.parsePeriod(period);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"mvuzo-salaries-" + p + ".csv\"")
                .contentType(new MediaType("text", "csv"))
                .body(payroll.bankFile(employerId, p));
    }

    @GetMapping("/ledger")
    Map<String, Object> ledger(@RequestAttribute(AuthFilter.EMPLOYER_ID) UUID employerId) {
        BigDecimal total = ledger.grandTotal();
        return Map.of("accounts", ledger.trialBalance(employerId), "grandTotal", total,
                "balanced", total.signum() == 0, "asOf", Instant.now(clock));
    }
}
