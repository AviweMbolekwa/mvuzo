package com.mvuzo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.mvuzo.common.ApiException;
import com.mvuzo.employer.Directory;
import com.mvuzo.employer.ProjectService;
import com.mvuzo.ledger.Ledger;
import com.mvuzo.payout.PayoutService;
import com.mvuzo.payroll.PayrollService;
import com.mvuzo.work.ClockService;
import com.mvuzo.work.ClockService.ClockRequest;
import com.mvuzo.work.OpenShiftService;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(properties = {
        "mvuzo.embedded-db.enabled=true",
        "mvuzo.embedded-db.persistent=false",
        "mvuzo.seed-demo=false",
        "mvuzo.fake-provider.auto-settle=false",
        "mvuzo.storage-dir=target/test-selfies",
        "mvuzo.webhook-secret=test-secret"
})
@AutoConfigureMockMvc
class FeaturesIntegrationTest {

    /** Tuesday 10 Nov 2026, 07:00 in South Africa */
    static final Instant MORNING = Instant.parse("2026-11-10T05:00:00Z");
    static final double LAT = -33.9022, LNG = 18.6290;

    @TestConfiguration
    static class Clocks {
        @Bean
        @Primary
        MutableClock testClock() {
            return new MutableClock(MORNING);
        }
    }

    @Autowired MutableClock clock;
    @Autowired Directory directory;
    @Autowired ClockService clockService;
    @Autowired OpenShiftService openShifts;
    @Autowired PayoutService payouts;
    @Autowired ProjectService projects;
    @Autowired PayrollService payroll;
    @Autowired Ledger ledger;
    @Autowired JdbcTemplate jdbc;
    @Autowired MockMvc mvc;

    final Random random = new Random();
    UUID employerId;
    Directory.Site site;

    @BeforeEach
    void employer() {
        clock.set(MORNING);
        employerId = directory.createEmployer("Feature Co " + UUID.randomUUID(), new BigDecimal("0.5000"),
                new BigDecimal("10.00"), new BigDecimal("50.00")).value().id();
        site = directory.createSite(employerId, "Yard", LAT, LNG, 150);
    }

    @AfterEach
    void ledgerStillBalances() {
        assertThat(ledger.grandTotal()).isEqualByComparingTo("0");
    }

    Directory.Worker worker(String rate) {
        return directory.createWorker(employerId, "Worker " + random.nextInt(100000), new BigDecimal(rate),
                new BigDecimal("160"), LocalDate.of(1990, 4, 1), "Capitec", "1234").value();
    }

    ClockRequest onSite() {
        byte[] b = new byte[1500];
        random.nextBytes(b);
        b[0] = (byte) 0xFF; b[1] = (byte) 0xD8; b[2] = (byte) 0xFF;
        return new ClockRequest(site.id(), LAT, LNG, 10.0, Base64.getEncoder().encodeToString(b));
    }

    void shift(Directory.Worker w, Instant start) {
        assertThat(clockService.clockIn(w.id(), onSite(), start).accepted()).isTrue();
        assertThat(clockService.clockOut(w.id(), onSite(), start.plus(Duration.ofHours(9))).accepted()).isTrue();
    }

    void settle(UUID payoutId) {
        var p = payouts.find(payoutId);
        payouts.applyProviderUpdate(p.providerRef(), "SETTLED", null);
    }

    @Test
    void onlyOneWorkerCanClaimAnOpenShift() throws Exception {
        List<Directory.Worker> crew = List.of(worker("40"), worker("40"), worker("40"), worker("40"));
        var posted = openShifts.post(employerId, site.id(), MORNING.plus(Duration.ofHours(1)),
                MORNING.plus(Duration.ofHours(9)), new BigDecimal("200"), "Cover for Sipho");
        assertThat(posted.notified()).isEqualTo(4);

        ExecutorService pool = Executors.newFixedThreadPool(4);
        List<Future<Boolean>> results = new ArrayList<>();
        for (Directory.Worker w : crew) {
            results.add(pool.submit((Callable<Boolean>) () -> {
                try {
                    openShifts.claim(w.id(), posted.shift().id());
                    return true;
                } catch (ApiException taken) {
                    return false;
                }
            }));
        }
        int winners = 0;
        for (Future<Boolean> f : results) if (f.get()) winners++;
        pool.shutdown();
        assertThat(winners).isEqualTo(1);
    }

    @Test
    void anOpenShiftIsPaidInFullWithItsBonusAtClockOut() {
        Directory.Worker w = worker("40.00");
        shift(w, MORNING.minus(Duration.ofDays(1))); // a normal shift first: net 356.40
        var shift = openShifts.post(employerId, site.id(), MORNING.plus(Duration.ofMinutes(20)),
                MORNING.plus(Duration.ofHours(9)), new BigDecimal("150.00"), null).shift();
        openShifts.claim(w.id(), shift.id());

        var in = clockService.clockIn(w.id(), onSite(), MORNING); // 20 minutes early is allowed
        assertThat(in.openShiftId()).isEqualTo(shift.id());
        var out = clockService.clockOut(w.id(), onSite(), MORNING.plus(Duration.ofHours(9)));

        assertThat(out.pay().net()).isEqualByComparingTo("356.40");
        assertThat(out.bonus().gross()).isEqualByComparingTo("150.00");
        assertThat(out.bonus().net()).isEqualByComparingTo("148.50"); // 1% UIF, under the tax threshold
        var instant = payouts.find(out.instantPayoutId());
        assertThat(instant.kind()).isEqualTo("BOUNTY");
        assertThat(instant.amount()).isEqualByComparingTo("504.90");
        assertThat(instant.fee()).isEqualByComparingTo("0.00");
        assertThat(instant.providerRef()).startsWith("fake_"); // sent to the bank after the commit

        clock.set(MORNING.plus(Duration.ofHours(10)));
        var b = payouts.balance(w.id());
        assertThat(b.paidInstantly()).isEqualByComparingTo("504.90");
        assertThat(b.advanceBase()).isEqualByComparingTo("356.40"); // only the normal shift counts
        assertThat(b.available()).isEqualByComparingTo("178.20");
        assertThat(openShifts.forEmployer(employerId).get(0).status()).isEqualTo("COMPLETED");
    }

    @Test
    void aWorkerOnShiftCannotClaimAnother() {
        Directory.Worker w = worker("40.00");
        clockService.clockIn(w.id(), onSite(), MORNING);
        var shift = openShifts.post(employerId, site.id(), MORNING.plus(Duration.ofHours(10)),
                MORNING.plus(Duration.ofHours(14)), BigDecimal.ZERO, null).shift();
        assertThatThrownBy(() -> openShifts.claim(w.id(), shift.id())).hasMessageContaining("Clock out");
        clockService.clockOut(w.id(), onSite(), MORNING.plus(Duration.ofHours(8)));
    }

    @Test
    void essentialsComeFromTheSameLimitWithNoFee() {
        Directory.Worker w = worker("40.00");
        shift(w, MORNING.minus(Duration.ofDays(1)));
        assertThat(payouts.balance(w.id()).available()).isEqualByComparingTo("178.20");

        assertThatThrownBy(() -> payouts.buyEssential(w.id(), "AIRTIME", "MTN", "12345", new BigDecimal("50"), "e0"))
                .hasMessageContaining("cellphone number");
        assertThatThrownBy(() -> payouts.buyEssential(w.id(), "ELECTRICITY", null, "01234567890", new BigDecimal("500"), "e1"))
                .hasMessageContaining("spend up to R178.20");

        var bought = payouts.buyEssential(w.id(), "ELECTRICITY", null, "0123 4567 890", new BigDecimal("150"), "e2").payout();
        assertThat(bought.status()).isEqualTo("SETTLED");
        assertThat(bought.fee()).isEqualByComparingTo("0.00");
        assertThat(bought.voucherCode().replace(" ", "")).hasSize(20).containsOnlyDigits();
        assertThat(bought.recipient()).isEqualTo("01234567890");
        assertThat(payouts.buyEssential(w.id(), "ELECTRICITY", null, "01234567890", new BigDecimal("150"), "e2")
                .replayed()).isTrue();
        assertThat(payouts.balance(w.id()).available()).isEqualByComparingTo("28.20");
    }

    @Test
    void milestonesArePaidFromTheProjectBudget() {
        Directory.Worker a = worker("40.00"), b = worker("40.00");
        BigDecimal bankBefore = ledger.balance(Ledger.employerBank(employerId));
        var p = projects.create(employerId, "Boundary wall", new BigDecimal("10000"));
        assertThat(p.escrowBalance()).isEqualByComparingTo("10000.00");

        p = projects.addMilestone(employerId, p.id(), "Foundations", new BigDecimal("6000"), List.of(a.id(), b.id()));
        UUID foundations = p.milestones().get(0).id();
        UUID projectId = p.id();
        assertThatThrownBy(() -> projects.addMilestone(employerId, projectId, "Walls", new BigDecimal("5000"),
                List.of(a.id()))).hasMessageContaining("R4000.00");

        projects.verify(employerId, projectId, foundations);
        assertThatThrownBy(() -> projects.verify(employerId, projectId, foundations)).hasMessageContaining("released");
        List<PayoutService.Payout> paid = jdbc.queryForList(
                "select id from payout where project_id = ?", UUID.class, projectId).stream().map(payouts::find).toList();
        assertThat(paid).hasSize(2).allMatch(x -> x.kind().equals("MILESTONE"));
        BigDecimal net = BigDecimal.ZERO;
        for (var x : paid) {
            settle(x.id());
            net = net.add(x.amount());
        }
        assertThat(net).isEqualByComparingTo("5940.00"); // 2 x 3000 less 1% UIF; under the tax threshold
        assertThat(projects.view(employerId, projectId).escrowBalance()).isEqualByComparingTo("4000.00");

        var closed = projects.close(employerId, projectId);
        assertThat(closed.status()).isEqualTo("CLOSED");
        assertThat(closed.escrowBalance()).isEqualByComparingTo("0.00");
        // Only the net pay left the employer's bank; the rest came back when the project closed
        assertThat(ledger.balance(Ledger.employerBank(employerId)).subtract(bankBefore)).isEqualByComparingTo("-5940.00");
    }

    @Test
    void payrollIncludesBonusesMilestonesSdlAndTheSarsReturn() {
        directory.updateSettings(employerId, new BigDecimal("0.5"), new BigDecimal("10.00"), new BigDecimal("50.00"), true);
        Directory.Worker w = worker("40.00");
        shift(w, MORNING.minus(Duration.ofDays(1)));
        var p = projects.create(employerId, "Paving", new BigDecimal("2000"));
        p = projects.addMilestone(employerId, p.id(), "Phase 1", new BigDecimal("1000"), List.of(w.id()));
        projects.verify(employerId, p.id(), p.milestones().get(0).id());
        UUID instant = jdbc.queryForObject("select id from payout where project_id = ?", UUID.class, p.id());
        settle(instant);

        clock.set(Instant.parse("2026-12-01T08:00:00Z"));
        var run = payroll.lock(employerId, YearMonth.of(2026, 11));
        var line = run.lines().get(0);
        assertThat(line.gross()).isEqualByComparingTo("1360.00");      // 360 shift + 1000 milestone
        assertThat(line.netAccrued()).isEqualByComparingTo("1346.40");
        assertThat(line.advances()).isEqualByComparingTo("990.00");     // milestone already paid
        assertThat(line.netDue()).isEqualByComparingTo("356.40");
        assertThat(run.sars().sdl()).isEqualByComparingTo("13.60");     // 1% of gross
        assertThat(run.sars().uif()).isEqualByComparingTo("27.20");     // both halves
        assertThat(run.sars().total()).isEqualByComparingTo("40.80");
        assertThat(run.sars().dueBy()).isEqualTo(LocalDate.of(2026, 12, 7));
        assertThat(ledger.balance(Ledger.sdlPayable(employerId))).isEqualByComparingTo("-13.60");
    }

    @Test
    void resettingAWorkersTokenLocksOutTheOldPhone() throws Exception {
        var created = directory.createWorker(employerId, "Lost Phone", new BigDecimal("40.00"), new BigDecimal("160"),
                LocalDate.of(1990, 1, 1), "FNB", "4321");
        String fresh = directory.resetWorkerToken(employerId, created.value().id());
        mvc.perform(get("/api/worker/me").header("Authorization", "Bearer " + created.secret()))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/worker/me").header("Authorization", "Bearer " + fresh)).andExpect(status().isOk());

        directory.setActive(employerId, created.value().id(), false);
        mvc.perform(get("/api/worker/me").header("Authorization", "Bearer " + fresh))
                .andExpect(status().isUnauthorized());
    }
}
