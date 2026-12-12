package com.mvuzo.demo;

import com.mvuzo.common.Times;
import com.mvuzo.dev.DemoCompany;
import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Keeps one demo company built ahead of time, so "Try the demo" opens straight away on a slow server.
 * A spare is only handed out on the day it was built, because its data is relative to that day.
 */
@Component
@ConditionalOnProperty(name = "mvuzo.public-demo.enabled", havingValue = "true")
public class DemoPool {
    private static final Logger log = LoggerFactory.getLogger(DemoPool.class);
    // Made-up company names; each demo gets one at random
    static final List<String> COMPANY_NAMES = List.of("Karoo Build Co", "Umzimvubu Construction",
            "Boland Brickworks", "Highveld Site Services", "Kei River Builders");

    // A ready-made company, and the day it was built
    private record Spare(DemoCompany.Built built, LocalDate day) {}

    private final DemoCompany demo;
    private final Clock clock;
    // The ready-made companies waiting for a visitor (normally just one)
    private final ConcurrentLinkedQueue<Spare> spares = new ConcurrentLinkedQueue<>();
    // True while a spare is being built, so we never build two at once
    private final AtomicBoolean refilling = new AtomicBoolean();
    /** Builds share it; the nightly wipe takes it alone, so it never empties tables under a build. */
    private final ReentrantReadWriteLock building = new ReentrantReadWriteLock();
    // One background thread that builds spares, so visitors don't wait for it
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "demo-pool");
        // A daemon thread doesn't stop the app from shutting down
        t.setDaemon(true);
        return t;
    });

    public DemoPool(DemoCompany demo, Clock clock) {
        this.demo = demo;
        this.clock = clock;
    }

    // As soon as the app is ready, build the first spare
    @EventListener(ApplicationReadyEvent.class)
    public void warmUp() {
        refillLater();
    }

    /** A spare built today, if there is one; a new spare starts building either way. */
    public Optional<DemoCompany.Built> take() {
        // Today's date in South Africa
        LocalDate today = LocalDate.ofInstant(clock.instant(), Times.SA);
        Optional<DemoCompany.Built> found = Optional.empty();
        // Take spares off the queue until we find one built today (older ones are thrown away)
        for (Spare s; (s = spares.poll()) != null; ) {
            if (s.day().equals(today)) {
                found = Optional.of(s.built());
                break;
            }
        }
        // Start building the next spare in the background
        refillLater();
        return found;
    }

    // Build a company right now (the visitor waits for it)
    public DemoCompany.Built buildNow() {
        // Many builds may hold the "read" lock at once; only the nightly wipe needs it alone
        building.readLock().lock();
        try {
            return demo.build(randomName());
        } finally {
            building.readLock().unlock();
        }
    }

    /** Runs the wipe once no company is being built, then drops the spare (it no longer exists) and builds a new one. */
    public void whileNothingIsBuilding(Runnable wipe) {
        // The "write" lock waits until every build has finished, and blocks new ones meanwhile
        building.writeLock().lock();
        try {
            spares.clear();
            wipe.run();
        } finally {
            building.writeLock().unlock();
        }
        // Build a fresh spare for the new day
        refillLater();
    }

    // Build a spare in the background, unless there already is one or one is being built
    private void refillLater() {
        if (!spares.isEmpty() || !refilling.compareAndSet(false, true)) return;
        worker.submit(() -> {
            try {
                // Note the day it's built on, then build it and add it to the queue
                LocalDate day = LocalDate.ofInstant(clock.instant(), Times.SA);
                spares.add(new Spare(buildNow(), day));
            } catch (RuntimeException e) {
                // Building failed: note it; a visitor can still build one on the spot
                log.warn("Couldn't build a spare demo company: {}", e.getMessage());
            } finally {
                // Allow the next refill
                refilling.set(false);
            }
        });
    }

    // Pick a random company name and add " (demo)"
    private static String randomName() {
        return COMPANY_NAMES.get((int) (Math.random() * COMPANY_NAMES.size())) + " (demo)";
    }
}
