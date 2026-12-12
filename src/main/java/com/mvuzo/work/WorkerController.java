package com.mvuzo.work;

import com.mvuzo.auth.AuthFilter;
import com.mvuzo.employer.Directory;
import com.mvuzo.payout.PayoutService;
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

    private final ClockService clock;
    private final PayoutService payouts;
    private final Directory directory;

    public WorkerController(ClockService clock, PayoutService payouts, Directory directory) {
        this.clock = clock;
        this.payouts = payouts;
        this.directory = directory;
    }

    @GetMapping("/me")
    Map<String, Object> me(@RequestAttribute(AuthFilter.WORKER_ID) UUID workerId) {
        Directory.Worker w = directory.worker(workerId);
        ClockService.OpenSession open = clock.openSession(workerId);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", w.fullName());
        body.put("hourlyRate", w.hourlyRate());
        body.put("sites", directory.sites(w.employerId()));
        body.put("clockedInSince", open == null ? null : open.startedAt());
        body.put("balance", payouts.balance(workerId));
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

    @GetMapping("/payouts")
    List<PayoutService.Payout> payouts(@RequestAttribute(AuthFilter.WORKER_ID) UUID workerId) {
        return payouts.forWorker(workerId, 50);
    }

    private static ResponseEntity<ClockService.ClockResult> respond(ClockService.ClockResult r) {
        return ResponseEntity.status(r.accepted() ? HttpStatus.OK : HttpStatus.UNPROCESSABLE_ENTITY).body(r);
    }
}
