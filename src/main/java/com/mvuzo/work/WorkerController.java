package com.mvuzo.work;

import com.mvuzo.auth.AuthFilter;
import com.mvuzo.employer.Directory;
import com.mvuzo.common.ApiException;
import com.mvuzo.common.Money;
import com.mvuzo.common.Times;
import com.mvuzo.payroll.PayslipService;
import java.time.Instant;
import org.springframework.web.bind.annotation.ResponseStatus;
import com.mvuzo.config.MvuzoProperties;
import com.mvuzo.pay.Earnings;
import com.mvuzo.pay.PayCalculator;
import com.mvuzo.payout.Essentials;
import com.mvuzo.payout.PayoutService;
import java.util.Collection;
import org.springframework.web.bind.annotation.PathVariable;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** What the worker's phone app calls. */
@RestController
@RequestMapping("/api/worker")
public class WorkerController {

    public record PayoutRequest(@NotNull BigDecimal amount) {}

    public record TimeFixRequest(@NotNull String kind, UUID siteId, Instant startedAt, @NotNull Instant endedAt,
                                 String note) {}

    public record EssentialRequest(@NotNull String type, String network, String recipient, @NotNull BigDecimal amount) {}

    private final ClockService clock;
    private final PayoutService payouts;
    private final Directory directory;
    private final OpenShiftService openShifts;
    private final Earnings earnings;
    private final PayCalculator pay;
    private final MvuzoProperties props;
    private final CorrectionService corrections;
    private final PayslipService payslips;

    public WorkerController(ClockService clock, PayoutService payouts, Directory directory, OpenShiftService openShifts,
                            Earnings earnings, PayCalculator pay, MvuzoProperties props, CorrectionService corrections,
                            PayslipService payslips) {
        this.props = props;
        this.corrections = corrections;
        this.payslips = payslips;
        this.clock = clock;
        this.payouts = payouts;
        this.directory = directory;
        this.openShifts = openShifts;
        this.earnings = earnings;
        this.pay = pay;
    }

    @GetMapping("/me")
    Map<String, Object> me(@RequestAttribute(AuthFilter.WORKER_ID) UUID workerId) {
        Directory.Worker w = directory.worker(workerId);
        ClockService.OpenSession open = clock.openSession(workerId);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", w.fullName());
        body.put("employer", directory.employer(w.employerId()).name());
        body.put("hourlyRate", w.hourlyRate());
        // Lets the app estimate pay ticking up during a shift; the server's figure at clock-out is final
        body.put("netRatePerHour", Money.round(w.hourlyRate().multiply(
                BigDecimal.ONE.subtract(earnings.effectiveRate(w)).subtract(pay.uifRate()))));
        body.put("bank", w.bankName() + " ****" + w.accountLast4());
        body.put("sites", directory.sites(w.employerId()));
        body.put("clockedInSince", open == null ? null : open.startedAt());
        body.put("clockedInSiteId", open == null ? null : open.siteId());
        body.put("onOpenShift", open != null && open.openShiftId() != null);
        body.put("balance", payouts.balance(workerId));
        body.put("demoMode", props.seedDemo() || props.publicDemo().enabled());
        return body;
    }

    @PostMapping("/clock-in")
    ResponseEntity<ClockService.ClockResult> clockIn(@RequestAttribute(AuthFilter.WORKER_ID) UUID workerId,
                                                     @Valid @RequestBody ClockService.ClockRequest req) {
        return respond(clock.clockIn(workerId, req));
    }

    @PostMapping("/clock-out")
    ResponseEntity<ClockService.ClockResult> clockOut(@RequestAttribute(AuthFilter.WORKER_ID) UUID workerId,
                                                      @Valid @RequestBody ClockService.ClockRequest req) {
        return respond(clock.clockOut(workerId, req));
    }

    @GetMapping("/balance")
    PayoutService.Balance balance(@RequestAttribute(AuthFilter.WORKER_ID) UUID workerId) {
        return payouts.balance(workerId);
    }

    @PostMapping("/payouts")
    ResponseEntity<PayoutService.Payout> requestPayout(@RequestAttribute(AuthFilter.WORKER_ID) UUID workerId,
                                                       @RequestHeader("Idempotency-Key") String key,
                                                       @Valid @RequestBody PayoutRequest req) {
        PayoutService.RequestResult result = payouts.request(workerId, req.amount(), key);
        PayoutService.Payout payout = payouts.dispatch(result.payout().id());
        return ResponseEntity.status(result.replayed() ? HttpStatus.OK : HttpStatus.CREATED).body(payout);
    }

    @GetMapping("/open-shifts")
    List<OpenShiftService.OpenShift> openShifts(@RequestAttribute(AuthFilter.WORKER_ID) UUID workerId) {
        return openShifts.forWorker(workerId);
    }

    @PostMapping("/open-shifts/{id}/claim")
    OpenShiftService.OpenShift claim(@RequestAttribute(AuthFilter.WORKER_ID) UUID workerId, @PathVariable UUID id) {
        return openShifts.claim(workerId, id);
    }

    @GetMapping("/corrections")
    List<CorrectionService.Correction> corrections(@RequestAttribute(AuthFilter.WORKER_ID) UUID workerId) {
        return corrections.forWorker(workerId);
    }

    @PostMapping("/corrections")
    @ResponseStatus(HttpStatus.CREATED)
    CorrectionService.Correction askForFix(@RequestAttribute(AuthFilter.WORKER_ID) UUID workerId,
                                           @Valid @RequestBody TimeFixRequest req) {
        return switch (req.kind()) {
            case "FORGOT_OUT" -> corrections.forgotClockOut(workerId, req.endedAt(), req.note());
            case "MISSED_SHIFT" -> {
                if (req.siteId() == null || req.startedAt() == null) {
                    throw ApiException.badRequest("missing", "Choose the site and the time you started.");
                }
                yield corrections.missedShift(workerId, req.siteId(), req.startedAt(), req.endedAt(), req.note());
            }
            default -> throw ApiException.badRequest("bad_kind", "kind must be FORGOT_OUT or MISSED_SHIFT");
        };
    }

    @GetMapping("/payslips")
    List<PayslipService.Summary> payslips(@RequestAttribute(AuthFilter.WORKER_ID) UUID workerId) {
        return payslips.list(workerId);
    }

    @GetMapping("/payslips/{period}")
    PayslipService.Payslip payslip(@RequestAttribute(AuthFilter.WORKER_ID) UUID workerId, @PathVariable String period) {
        return payslips.forWorker(workerId, Times.parsePeriod(period));
    }

    @GetMapping("/essentials")
    Collection<Essentials.Product> catalogue() {
        return Essentials.CATALOGUE.values().stream()
                .sorted(java.util.Comparator.comparing(Essentials.Product::label)).toList();
    }

    @PostMapping("/essentials")
    ResponseEntity<PayoutService.Payout> buy(@RequestAttribute(AuthFilter.WORKER_ID) UUID workerId,
                                             @RequestHeader("Idempotency-Key") String key,
                                             @Valid @RequestBody EssentialRequest req) {
        var result = payouts.buyEssential(workerId, req.type(), req.network(), req.recipient(), req.amount(), key);
        return ResponseEntity.status(result.replayed() ? HttpStatus.OK : HttpStatus.CREATED).body(result.payout());
    }

    @GetMapping("/payouts")
    List<PayoutService.Payout> payouts(@RequestAttribute(AuthFilter.WORKER_ID) UUID workerId) {
        return payouts.forWorker(workerId, 50);
    }

    private static ResponseEntity<ClockService.ClockResult> respond(ClockService.ClockResult r) {
        return ResponseEntity.status(r.accepted() ? HttpStatus.OK : HttpStatus.UNPROCESSABLE_ENTITY).body(r);
    }
}
