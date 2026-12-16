package com.mvuzo.demo;

import com.mvuzo.common.ApiException;
import com.mvuzo.config.MvuzoProperties;
import com.mvuzo.dev.DemoCompany;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * "Try the demo" on the public website: each visitor gets their own demo company, so nobody sees or
 * changes anyone else's. Limited per visitor, per day and in parallel; everything is wiped nightly.
 */
@RestController
@RequestMapping("/api/demo")
public class PublicDemoController {

    private final MvuzoProperties.PublicDemo settings;
    // A company built in advance (only exists when the public demo is switched on)
    private final DemoPool pool;
    private final JdbcTemplate jdbc;
    private final Clock clock;
    // Limits how many companies can be built at the same time
    private final Semaphore building;
    // For each visitor's address: when they started their recent demos
    private final Map<String, Deque<Instant>> recent = new ConcurrentHashMap<>();

    public PublicDemoController(MvuzoProperties props, org.springframework.beans.factory.ObjectProvider<DemoPool> pool,
                                JdbcTemplate jdbc, Clock clock) {
        this.settings = props.publicDemo();
        // getIfAvailable: the pool is null when the public demo is switched off
        this.pool = pool.getIfAvailable();
        this.jdbc = jdbc;
        this.clock = clock;
        // Allow "atOnce" builds at the same time (at least 1)
        this.building = new Semaphore(Math.max(1, settings.atOnce()));
    }

    // GET /api/demo: tells the start page whether to show the "Try the demo" button
    @GetMapping
    Map<String, Object> info() {
        return Map.of("enabled", settings.enabled());
    }

    // POST /api/demo/start: the visitor clicked "Try the demo"
    @PostMapping("/start")
    @ResponseStatus(HttpStatus.CREATED)
    Map<String, Object> start(HttpServletRequest request) {
        // Switched off: act as if this address doesn't exist
        if (!settings.enabled()) throw ApiException.notFound("Demo");
        // Stop one visitor from starting too many
        allowVisitor(request.getRemoteAddr());
        // Count the companies created in the last 24 hours
        Long today = jdbc.queryForObject("select count(*) from employer where created_at > ?", Long.class,
                java.sql.Timestamp.from(clock.instant().minus(Duration.ofDays(1))));
        // Too many today: ask the visitor to come back tomorrow
        if (today != null && today >= settings.perDay()) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "demo_full",
                    "The demo has had a lot of visitors today. Please try again tomorrow.");
        }
        // Use the company built in advance, if there is one
        DemoCompany.Built built = pool.take().orElse(null);
        if (built == null) {
            // None ready: build one now, unless too many are already being built
            if (!building.tryAcquire()) {
                throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "busy",
                        "Other demos are being set up right now. Try again in a minute.");
            }
            try {
                built = pool.buildNow();
            } finally {
                // Always free the slot, even if building failed
                building.release();
            }
        }
        // Answer with the employer key and a link to each worker's phone app
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("employerKey", built.employerKey());
        body.put("lenderLink", "/lender.html#k=" + built.lenderKey());
        body.put("workers", built.workers().stream()
                .map(w -> Map.of("name", w.name(), "link", "/app/#t=" + w.token())).toList());
        return body;
    }

    /** At most a few demos per visitor an hour. Behind the host's proxy the address comes from X-Forwarded-For. */
    private void allowVisitor(String address) {
        Instant now = clock.instant();
        // This visitor's list of start times (a new empty list the first time)
        Deque<Instant> times = recent.computeIfAbsent(address == null ? "?" : address, a -> new ArrayDeque<>());
        // Only one request at a time may change this visitor's list
        synchronized (times) {
            // Forget start times older than an hour
            while (!times.isEmpty() && times.peekFirst().isBefore(now.minus(Duration.ofHours(1)))) times.pollFirst();
            // Still too many in the last hour: say no
            if (times.size() >= settings.perVisitorPerHour()) {
                throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "too_many",
                        "You've started a few demos already. Use the one you have, or try again in an hour.");
            }
            // Remember this one
            times.addLast(now);
        }
        if (recent.size() > 10_000) recent.clear(); // keep memory bounded
    }
}
