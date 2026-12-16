package com.mvuzo.dev;

import com.mvuzo.common.ApiException;
import com.mvuzo.common.Times;
import com.mvuzo.employer.Directory;
import com.mvuzo.payout.PayoutService;
import com.mvuzo.employer.ProjectService;
import com.mvuzo.funding.FundingService;
import com.mvuzo.work.ClockService;
import com.mvuzo.work.OpenShiftService;
import com.mvuzo.work.CorrectionService;
import com.mvuzo.payroll.PayrollService;
import java.time.YearMonth;
import com.mvuzo.work.ClockService.ClockRequest;
import java.math.BigDecimal;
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
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Builds a fictional employer with last month's and this month's shifts, a closed payroll month,
 * early payouts, open shifts, a project and a time fix. Every shift goes through the real clock-in
 * rules and ledger. Used by the local seed and by the public "Try the demo" button.
 */
@Service
public class DemoCompany {
    private static final Logger log = LoggerFactory.getLogger(DemoCompany.class);
    // The made-up building site's GPS point (Bellville, Cape Town)
    private static final double SITE_LAT = -33.9022;
    private static final double SITE_LNG = 18.6290;

    // One made-up worker: name, job, hourly rate, date of birth, bank and last 4 account digits
    private record Person(String name, String occupation, String rate, LocalDate dob, String bank, String last4) {}

    // The five demo workers. Johan's account ends in 0000, so the pretend bank fails his payouts.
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
    private final FundingService funding;
    // Random numbers make each demo a little different (times, GPS positions, days off)
    private final Random random = new Random();
    // Lets us save many shifts in one transaction
    private final TransactionTemplate history;

    // A worker's name and their app token
    public record Login(String name, String token) {}

    // What was built: the company, its sign-in key, its lender's key, the workers' logins and how many shifts
    public record Built(UUID employerId, String employerKey, String lenderKey, List<Login> workers, int shifts) {}

    public DemoCompany(Directory directory, ClockService clockService, PayoutService payouts, Clock clock,
                      OpenShiftService openShifts, ProjectService projects, PayrollService payroll,
                      CorrectionService corrections, FundingService funding, PlatformTransactionManager txManager) {
        this.history = new TransactionTemplate(txManager);
        this.payroll = payroll;
        this.corrections = corrections;
        this.funding = funding;
        this.directory = directory;
        this.clockService = clockService;
        this.payouts = payouts;
        this.clock = clock;
        this.openShifts = openShifts;
        this.projects = projects;
    }

    // Build the whole demo company
    public Built build(String companyName) {
        // The company: workers may take 50% of earned pay early, R10 fee per payout, R50 minimum
        var employer = directory.createEmployer(companyName, new BigDecimal("0.5000"),
                new BigDecimal("10.00"), new BigDecimal("50.00"));
        // Its address and one work site with a 150 m circle
        UUID emp = employer.value().id();
        directory.updateAddress(emp, "4 Demo Road, Bellville, 7530 (made-up address)");
        Directory.Site site = directory.createSite(emp, "Bellville yard", SITE_LAT, SITE_LNG, 150);

        // Add the five workers (176 usual hours a month) and keep their app tokens
        List<Login> logins = new ArrayList<>();
        List<UUID> workers = new ArrayList<>();
        for (Person p : PEOPLE) {
            var created = directory.createWorker(emp, p.name(), p.occupation(), new BigDecimal(p.rate()), new BigDecimal("176"),
                    p.dob(), p.bank(), p.last4());
            workers.add(created.value().id());
            logins.add(new Login(p.name(), created.secret()));
        }

        // Start the history on the 1st of last month
        Instant now = clock.instant();
        LocalDate today = LocalDate.ofInstant(now, Times.SA);
        LocalDate day = Times.period(now).minusMonths(1).atDay(1);
        // The history is one transaction: a few hundred clock-ins committed one by one is slow on a remote database
        long started = System.nanoTime();
        LocalDate firstDay = day;
        Integer shifts = history.execute(tx -> {
            int n = 0;
            // Every day up to yesterday...
            for (LocalDate d = firstDay; d.isBefore(today); d = d.plusDays(1)) {
                // ...skipping weekends...
                if (d.getDayOfWeek() == DayOfWeek.SATURDAY || d.getDayOfWeek() == DayOfWeek.SUNDAY) continue;
                // ...each worker...
                for (int i = 0; i < workers.size(); i++) {
                    if (random.nextInt(14) == 0) continue; // the odd day off
                    // ...clocks in around 07:00 (a few minutes either way) and out around 16:00
                    Instant in = at(d, LocalTime.of(7, 0).plusMinutes(random.nextInt(12) - 4));
                    Instant out = at(d, LocalTime.of(16, 0).plusMinutes(random.nextInt(25) - 5));
                    // Through the real clock-in and clock-out rules; count the shifts that were accepted
                    if (clockService.clockIn(workers.get(i), request(site.id()), in).accepted()
                            && clockService.clockOut(workers.get(i), request(site.id()), out).accepted()) {
                        n++;
                    }
                }
            }
            return n;
        });

        // Last month is closed and paid, so everyone has a payslip
        YearMonth lastMonth = Times.period(now).minusMonths(1);
        payroll.lock(emp, lastMonth);
        payroll.approve(emp, lastMonth);

        // Johan says he worked last Saturday but his phone didn't record it; the manager hasn't decided yet
        // Find the most recent Saturday before today
        LocalDate saturday = today.minusDays(1);
        while (saturday.getDayOfWeek() != DayOfWeek.SATURDAY) saturday = saturday.minusDays(1);
        try {
            corrections.missedShift(workers.get(3), site.id(), at(saturday, LocalTime.of(7, 0)),
                    at(saturday, LocalTime.of(13, 0)), "Came in for the Saturday delivery, my phone was off all day");
        } catch (ApiException e) {
            log.info("Skipped the demo time fix: {}", e.getMessage());
        }

        // A clock-in attempt from 2.4 km away, which the geofence rejects
        // This morning's start: 07:02, or 45 minutes ago if it's still early
        Instant startToday = earlierOf(at(today, LocalTime.of(7, 2)), now.minus(Duration.ofMinutes(45)));
        clockService.clockIn(workers.get(1), new ClockRequest(site.id(), -33.8840, 18.6420, 12.0, selfie()),
                startToday.minus(Duration.ofMinutes(9)));
        // Three people on site right now
        for (int i : new int[] {0, 1, 4}) {
            clockService.clockIn(workers.get(i), request(site.id()), startToday.plus(Duration.ofMinutes(i)));
        }

        // A made-up lender, already checked, funds early pay: up to R20 000 owed at a time, R8 a payout,
        // repaid by the 5th of the next month. The number starts with DEMO so it can't be mistaken for a real one.
        var lender = funding.createLender("Rooibos Capital (demo)", "DEMO-" + UUID.randomUUID().toString().substring(0, 8),
                "lender@example.com");
        funding.setStatus(lender.value().id(), "VERIFIED");
        funding.setSeeking(emp, true);
        var offer = funding.offer(lender.value().id(), emp, new BigDecimal("20000.00"), new BigDecimal("8.00"), 5);
        UUID agreement = funding.accept(emp, offer.id()).id();

        // Three early payouts
        requestPayout(workers.get(0), "300.00", agreement);
        requestPayout(workers.get(3), "200.00", agreement); // account 0000: the fake bank fails it and it is reversed
        requestPayout(workers.get(2), "250.00", agreement);

        // An urgent shift nobody has taken yet, and one Lerato has already claimed
        // Tomorrow's date, for the open shifts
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

        // Note how long it took, and hand back the sign-in details
        log.info("Built demo company in {} ms ({} shifts)", (System.nanoTime() - started) / 1_000_000, shifts);
        return new Built(emp, employer.secret(), lender.secret(), logins, shifts);
    }

    // Ask for early pay and send it to the pretend bank (skipped if the worker hasn't earned enough)
    private void requestPayout(UUID workerId, String amount, UUID agreement) {
        try {
            var result = payouts.request(workerId, new BigDecimal(amount), "seed-" + UUID.randomUUID(), agreement);
            payouts.dispatch(result.payout().id());
        } catch (ApiException e) {
            log.info("Skipped a demo payout: {}", e.getMessage());
        }
    }

    // A clock-in from somewhere inside the site's circle, with a good GPS reading and a fresh photo
    private ClockRequest request(UUID siteId) {
        double north = (random.nextDouble() - 0.5) * 0.0010; // up to about 55 m either way
        double east = (random.nextDouble() - 0.5) * 0.0010;
        return new ClockRequest(siteId, SITE_LAT + north, SITE_LNG + east, 5.0 + random.nextInt(20), selfie());
    }

    /** A unique placeholder "photo": a JPEG header followed by random bytes. */
    private String selfie() {
        // 2 KB of random bytes, starting with the 3 bytes every JPEG starts with
        byte[] bytes = new byte[2048];
        random.nextBytes(bytes);
        bytes[0] = (byte) 0xFF;
        bytes[1] = (byte) 0xD8;
        bytes[2] = (byte) 0xFF;
        return Base64.getEncoder().encodeToString(bytes);
    }

    // A date and a time of day in South Africa, as a moment in time
    private static Instant at(LocalDate day, LocalTime time) {
        return day.atTime(time).atZone(Times.SA).toInstant();
    }

    // Whichever of the two moments comes first
    private static Instant earlierOf(Instant a, Instant b) {
        return a.isBefore(b) ? a : b;
    }
}
