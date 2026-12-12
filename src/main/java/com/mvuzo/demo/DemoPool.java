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
    static final List<String> COMPANY_NAMES = List.of("Karoo Build Co", "Umzimvubu Construction",
            "Boland Brickworks", "Highveld Site Services", "Kei River Builders");

    private record Spare(DemoCompany.Built built, LocalDate day) {}

    private final DemoCompany demo;
    private final Clock clock;
    private final ConcurrentLinkedQueue<Spare> spares = new ConcurrentLinkedQueue<>();
    private final AtomicBoolean refilling = new AtomicBoolean();
    /** Builds share it; the nightly wipe takes it alone, so it never empties tables under a build. */
    private final ReentrantReadWriteLock building = new ReentrantReadWriteLock();
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "demo-pool");
        t.setDaemon(true);
        return t;
    });

    public DemoPool(DemoCompany demo, Clock clock) {
        this.demo = demo;
        this.clock = clock;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void warmUp() {
        refillLater();
    }

    /** A spare built today, if there is one; a new spare starts building either way. */
    public Optional<DemoCompany.Built> take() {
        LocalDate today = LocalDate.ofInstant(clock.instant(), Times.SA);
        Optional<DemoCompany.Built> found = Optional.empty();
        for (Spare s; (s = spares.poll()) != null; ) {
            if (s.day().equals(today)) {
                found = Optional.of(s.built());
                break;
            }
        }
        refillLater();
        return found;
    }

    public DemoCompany.Built buildNow() {
        building.readLock().lock();
        try {
            return demo.build(randomName());
        } finally {
            building.readLock().unlock();
        }
    }

    /** Runs the wipe once no company is being built, then drops the spare (it no longer exists) and builds a new one. */
    public void whileNothingIsBuilding(Runnable wipe) {
        building.writeLock().lock();
        try {
            spares.clear();
            wipe.run();
        } finally {
            building.writeLock().unlock();
        }
        refillLater();
    }

    private void refillLater() {
        if (!spares.isEmpty() || !refilling.compareAndSet(false, true)) return;
        worker.submit(() -> {
            try {
                LocalDate day = LocalDate.ofInstant(clock.instant(), Times.SA);
                spares.add(new Spare(buildNow(), day));
            } catch (RuntimeException e) {
                log.warn("Couldn't build a spare demo company: {}", e.getMessage());
            } finally {
                refilling.set(false);
            }
        });
    }

    private static String randomName() {
        return COMPANY_NAMES.get((int) (Math.random() * COMPANY_NAMES.size())) + " (demo)";
    }
}
