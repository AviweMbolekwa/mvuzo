package com.mvuzo.demo;

import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Public demo only: wipes every demo company at 03:00 South African time. TRUNCATE empties whole
 * tables; the ledger's row-by-row append-only rules still block any UPDATE or DELETE during the day.
 */
// @EnableScheduling lets methods run on a timer; this class only exists on the public website
@Component
@EnableScheduling
@ConditionalOnProperty(name = "mvuzo.public-demo.enabled", havingValue = "true")
public class NightlyReset {
    private static final Logger log = LoggerFactory.getLogger(NightlyReset.class);
    private final JdbcTemplate jdbc;
    private final DemoPool pool;

    public NightlyReset(JdbcTemplate jdbc, DemoPool pool) {
        this.jdbc = jdbc;
        this.pool = pool;
    }

    // Runs every day at 03:00:00 Johannesburg time ("second minute hour day month weekday")
    @Scheduled(cron = "0 0 3 * * *", zone = "Africa/Johannesburg")
    public void wipe() {
        // Wait until no demo company is half-built, then empty the tables
        pool.whileNothingIsBuilding(this::truncateAll);
    }

    /** A visitor clicking at 03:00 can briefly hold a lock the wipe needs; then it tries again. */
    private void truncateAll() {
        // Ask the database for the name of every table, except Flyway's record of which migrations ran
        List<String> tables = jdbc.queryForList("""
                select quote_ident(tablename) from pg_tables
                where schemaname = current_schema() and tablename <> 'flyway_schema_history'""", String.class);
        // Nothing to empty
        if (tables.isEmpty()) return;
        // Try up to 5 times
        for (int attempt = 1; ; attempt++) {
            try {
                // Empty all the tables in one go and restart their counters
                jdbc.execute("truncate table " + String.join(", ", tables) + " restart identity cascade");
                log.info("Nightly demo reset: emptied {} tables", tables.size());
                return;
            } catch (DataAccessException e) {
                // Fifth failure: give up and let the error show in the log
                if (attempt == 5) throw e;
                log.info("Nightly demo reset waiting for a visitor's request (attempt {})", attempt);
                try {
                    // Wait a bit longer each time: 2 s, 4 s, 6 s, 8 s
                    Thread.sleep(2000L * attempt);
                } catch (InterruptedException ie) {
                    // The app is shutting down: stop waiting
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
    }
}
