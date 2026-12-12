package com.mvuzo.dev;

import com.mvuzo.common.ApiException;
import com.mvuzo.common.Times;
import com.mvuzo.employer.Directory;
import com.mvuzo.payout.PayoutService;
import com.mvuzo.employer.ProjectService;
import com.mvuzo.work.ClockService;
import com.mvuzo.work.OpenShiftService;
import com.mvuzo.work.CorrectionService;
import com.mvuzo.payroll.PayrollService;
import java.time.YearMonth;
import com.mvuzo.work.ClockService.ClockRequest;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Fills an empty database with a fictional employer, last month's and this month's shifts and a
 * few early payouts. Every shift goes through the real clock-in rules and ledger.
 * Credentials are written to data/demo-credentials.txt, never to the log.
 */
@Component
@ConditionalOnProperty(name = "mvuzo.seed-demo", havingValue = "true")
public class DemoSeeder implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(DemoSeeder.class);
    private static final Path CREDENTIALS = Path.of("data", "demo-credentials.txt");
    private static final double SITE_LAT = -33.9022;
    private static final double SITE_LNG = 18.6290;

    private record Person(String name, String occupation, String rate, LocalDate dob, String bank, String last4) {}

    private static final List<Person> PEOPLE = List.of(
            new Person("Thandiwe Nkosi", "General worker", "38.00", LocalDate.of(1994, 5, 12), "Capitec", "4821"),
            new Person("Sipho Dlamini", "Bricklayer", "42.00", LocalDate.of(1989, 9, 3), "FNB", "1937"),
            new Person("Lerato Mokoena", "Bricklayer", "40.00", LocalDate.of(1997, 1, 22), "Standard Bank", "5502"),
            new Person("Johan van Wyk", "General worker", "35.00", LocalDate.of(1985, 11, 30), "Absa", "0000"),
            new Person("Naledi Khumalo", "Site supervisor", "120.00", LocalDate.of(1983, 7, 18), "Nedbank", "7714"));

    private final Directory directory;
    private final ClockService clockService;
    private final PayoutService payouts;
    private final Clock clock;
    private final OpenShiftService openShifts;
    private final ProjectService projects;
    private final PayrollService payroll;
    private final CorrectionService corrections;
    private final Random random = new Random(42);

    public DemoSeeder(Directory directory, ClockService clockService, PayoutService payouts, Clock clock,
                      OpenShiftService openShifts, ProjectService projects, PayrollService payroll,
                      CorrectionService corrections) {
        this.payroll = payroll;
        this.corrections = corrections;
        this.directory = directory;
        this.clockService = clockService;
        this.payouts = payouts;
        this.clock = clock;
        this.openShifts = openShifts;
        this.projects = projects;
    }

    @Override
    public void run(ApplicationArguments args) throws IOException {
        if (directory.employerCount() > 0) {
            log.info("Demo data already loaded. Sign-in keys are in {}", CREDENTIALS.toAbsolutePath());
            return;
        }
        var employer = directory.createEmployer("Karoo Build Co (demo)", new BigDecimal("0.5000"),
                new BigDecimal("10.00"), new BigDecimal("50.00"));
        UUID emp = employer.value().id();
        directory.updateAddress(emp, "4 Demo Road, Bellville, 7530 (made-up address)");
        Directory.Site site = directory.createSite(emp, "Bellville yard", SITE_LAT, SITE_LNG, 150);

        StringBuilder creds = new StringBuilder("""
                Mvuzo demo sign-in keys (local demo data only)

                Employer dashboard key (paste it at http://localhost:8080):
                """).append(employer.secret()).append("\n\nWorker app links (open one on a phone or in a private window):\n");
        List<UUID> workers = new ArrayList<>();
        for (Person p : PEOPLE) {
            var created = directory.createWorker(emp, p.name(), p.occupation(), new BigDecimal(p.rate()), new BigDecimal("176"),
                    p.dob(), p.bank(), p.last4());
            workers.add(created.value().id());
            creds.append(String.format("%-16s http://localhost:8080/app/#t=%s%n", p.name(), created.secret()));
        }

        Instant now = clock.instant();
        LocalDate today = LocalDate.ofInstant(now, Times.SA);
        LocalDate day = Times.period(now).minusMonths(1).atDay(1);
        int shifts = 0;
        for (; day.isBefore(today); day = day.plusDays(1)) {
            if (day.getDayOfWeek() == DayOfWeek.SATURDAY || day.getDayOfWeek() == DayOfWeek.SUNDAY) continue;
            for (int i = 0; i < workers.size(); i++) {
                if (random.nextInt(14) == 0) continue; // the odd day off
                Instant in = at(day, LocalTime.of(7, 0).plusMinutes(random.nextInt(12) - 4));
                Instant out = at(day, LocalTime.of(16, 0).plusMinutes(random.nextInt(25) - 5));
                if (clockService.clockIn(workers.get(i), request(site.id()), in).accepted()
                        && clockService.clockOut(workers.get(i), request(site.id()), out).accepted()) {
                    shifts++;
                }
            }
        }

        // Last month is closed and paid, so everyone has a payslip
        YearMonth lastMonth = Times.period(now).minusMonths(1);
        payroll.lock(emp, lastMonth);
        payroll.approve(emp, lastMonth);

        // Johan says he worked last Saturday but his phone didn't record it; the manager hasn't decided yet
        LocalDate saturday = today.minusDays(1);
        while (saturday.getDayOfWeek() != DayOfWeek.SATURDAY) saturday = saturday.minusDays(1);
        try {
            corrections.missedShift(workers.get(3), site.id(), at(saturday, LocalTime.of(7, 0)),
                    at(saturday, LocalTime.of(13, 0)), "Came in for the Saturday delivery, my phone was off all day");
        } catch (ApiException e) {
            log.info("Skipped the demo time fix: {}", e.getMessage());
        }

        // A clock-in attempt from 2.4 km away, which the geofence rejects
        Instant startToday = earlierOf(at(today, LocalTime.of(7, 2)), now.minus(Duration.ofMinutes(45)));
        clockService.clockIn(workers.get(1), new ClockRequest(site.id(), -33.8840, 18.6420, 12.0, selfie()),
                startToday.minus(Duration.ofMinutes(9)));
        // Three people on site right now
        for (int i : new int[] {0, 1, 4}) {
            clockService.clockIn(workers.get(i), request(site.id()), startToday.plus(Duration.ofMinutes(i)));
        }

        requestPayout(workers.get(0), "300.00");
        requestPayout(workers.get(3), "200.00"); // account 0000: the fake bank fails it and it is reversed
        requestPayout(workers.get(2), "250.00");

        // An urgent shift nobody has taken yet, and one Lerato has already claimed
        LocalDate tomorrow = today.plusDays(1);
        openShifts.post(emp, site.id(), at(tomorrow, LocalTime.of(7, 0)), at(tomorrow, LocalTime.of(16, 0)),
                new BigDecimal("250.00"), "Cover for a sick day");
        var claimed = openShifts.post(emp, site.id(), at(tomorrow.plusDays(1), LocalTime.of(18, 0)),
                at(tomorrow.plusDays(1), LocalTime.of(23, 0)), new BigDecimal("150.00"), "Night pour, slab 2");
        openShifts.claim(workers.get(2), claimed.shift().id());

        // A project with one milestone paid and one waiting for the site manager
        var wall = projects.create(emp, "Boundary wall, Erf 1203", new BigDecimal("24000.00"));
        wall = projects.addMilestone(emp, wall.id(), "Foundations", new BigDecimal("6000.00"),
                List.of(workers.get(0), workers.get(1)));
        projects.verify(emp, wall.id(), wall.milestones().get(0).id());
        projects.addMilestone(emp, wall.id(), "Brickwork to wall plate", new BigDecimal("9000.00"),
                List.of(workers.get(0), workers.get(1), workers.get(2)));

        // Airtime bought from earned wages, no fee (a made-up number)
        try {
            payouts.buyEssential(workers.get(2), "AIRTIME", "MTN", "0820000000", new BigDecimal("50.00"), "seed-airtime");
        } catch (ApiException e) {
            log.info("Skipped the demo airtime: {}", e.getMessage());
        }

        Files.createDirectories(CREDENTIALS.getParent());
        Files.writeString(CREDENTIALS, creds.toString());
        log.info("Loaded demo data: {} shifts for {} workers. Sign-in keys are in {}", shifts, workers.size(),
                CREDENTIALS.toAbsolutePath());
    }

    private void requestPayout(UUID workerId, String amount) {
        try {
            var result = payouts.request(workerId, new BigDecimal(amount), "seed-" + UUID.randomUUID());
            payouts.dispatch(result.payout().id());
        } catch (ApiException e) {
            log.info("Skipped a demo payout: {}", e.getMessage());
        }
    }

    private ClockRequest request(UUID siteId) {
        double north = (random.nextDouble() - 0.5) * 0.0010; // up to about 55 m either way
        double east = (random.nextDouble() - 0.5) * 0.0010;
        return new ClockRequest(siteId, SITE_LAT + north, SITE_LNG + east, 5.0 + random.nextInt(20), selfie());
    }

    /** A unique placeholder "photo": a JPEG header followed by random bytes. */
    private String selfie() {
        byte[] bytes = new byte[2048];
        random.nextBytes(bytes);
        bytes[0] = (byte) 0xFF;
        bytes[1] = (byte) 0xD8;
        bytes[2] = (byte) 0xFF;
        return Base64.getEncoder().encodeToString(bytes);
    }

    private static Instant at(LocalDate day, LocalTime time) {
        return day.atTime(time).atZone(Times.SA).toInstant();
    }

    private static Instant earlierOf(Instant a, Instant b) {
        return a.isBefore(b) ? a : b;
    }
}
