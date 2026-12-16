package com.mvuzo.dev;

import com.mvuzo.employer.Directory;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Local development: fills an empty database with one demo company. Sign-in keys are written to
 * data/demo-credentials.txt, never to the log.
 */
// Only switched on when mvuzo.seed-demo is true. Spring runs it once, right after the app starts.
@Component
@ConditionalOnProperty(name = "mvuzo.seed-demo", havingValue = "true")
public class DemoSeeder implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(DemoSeeder.class);
    // The file where the sign-in keys are written
    private static final Path CREDENTIALS = Path.of("data", "demo-credentials.txt");

    private final Directory directory;
    private final DemoCompany demo;

    public DemoSeeder(Directory directory, DemoCompany demo) {
        this.directory = directory;
        this.demo = demo;
    }

    @Override
    public void run(ApplicationArguments args) throws IOException {
        // If the database already has a company, don't add another one
        if (directory.employerCount() > 0) {
            log.info("Demo data already loaded. Sign-in keys are in {}", CREDENTIALS.toAbsolutePath());
            return;
        }
        // Create the made-up company, its workers and a few weeks of shifts
        DemoCompany.Built built = demo.build("Karoo Build Co (demo)");
        // Write the employer key at the top of the file
        StringBuilder creds = new StringBuilder("""
                Mvuzo demo sign-in keys (local demo data only)

                Employer dashboard key (paste it at http://localhost:8080):
                """).append(built.employerKey())
                .append("\n\nLender page (funds this company's early pay):\nhttp://localhost:8080/lender.html#k=")
                .append(built.lenderKey())
                .append("\n\nWorker app links (open one on a phone or in a private window):\n");
        // Then one line per worker with their personal app link
        for (DemoCompany.Login l : built.workers()) {
            creds.append(String.format("%-16s http://localhost:8080/app/#t=%s%n", l.name(), l.token()));
        }
        // Save the file (creating the data folder if needed)
        Files.createDirectories(CREDENTIALS.getParent());
        Files.writeString(CREDENTIALS, creds.toString());
        // Say where to find it, without printing the keys themselves
        log.info("Loaded demo data: {} shifts for {} workers. Sign-in keys are in {}", built.shifts(),
                built.workers().size(), CREDENTIALS.toAbsolutePath());
    }
}
