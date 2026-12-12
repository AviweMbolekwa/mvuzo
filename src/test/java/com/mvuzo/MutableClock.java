package com.mvuzo;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicReference;

// A pretend clock for tests. The app asks it for the time, and the test can set it or move it forward,
// so a whole day of shifts runs in milliseconds.
class MutableClock extends Clock {
    // The current pretend time (AtomicReference is safe to change from several threads)
    private final AtomicReference<Instant> now;

    // Start the clock at a chosen moment
    MutableClock(Instant start) {
        this.now = new AtomicReference<>(start);
    }

    // Jump to a moment
    void set(Instant instant) { now.set(instant); }

    // Move forward, such as by 9 hours
    void advance(Duration d) { now.updateAndGet(i -> i.plus(d)); }

    // The three methods every Clock must have: its time zone, a copy in another zone, and the current moment
    @Override public ZoneId getZone() { return ZoneOffset.UTC; }

    @Override public Clock withZone(ZoneId zone) { return this; }

    @Override public Instant instant() { return now.get(); }
}
