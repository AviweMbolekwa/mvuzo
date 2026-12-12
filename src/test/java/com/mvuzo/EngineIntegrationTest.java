package com.mvuzo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.mvuzo.common.ApiException;
import com.mvuzo.config.MvuzoProperties;
import com.mvuzo.employer.Directory;
import com.mvuzo.ledger.Ledger;
import com.mvuzo.payout.PayoutService;
import com.mvuzo.payout.WebhookSignature;
import com.mvuzo.payroll.PayrollService;
import com.mvuzo.work.ClockService;
import com.mvuzo.work.ClockService.ClockRequest;
import java.math.BigDecimal;
import java.time.Clock;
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
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

// Starts the whole app for these tests with its own throwaway database, no demo data,
// and a pretend bank that waits to be told whether a payment arrived
@SpringBootTest(properties = {
        "mvuzo.embedded-db.enabled=true",
        "mvuzo.embedded-db.persistent=false",
        "mvuzo.seed-demo=false",
        "mvuzo.fake-provider.auto-settle=false",
        "mvuzo.storage-dir=target/test-selfies",
        "mvuzo.webhook-secret=test-secret"
})
// MockMvc lets the tests call the app's web addresses without a real browser or network
@AutoConfigureMockMvc
class EngineIntegrationTest {

    /** 10 Nov 2026, 07:00 in South Africa */
    // (10 November 2026 is actually a Tuesday; no test depends on the weekday)
    static final Instant MONDAY_7AM = Instant.parse("2026-11-10T05:00:00Z");
    // The test site's GPS point
    static final double LAT = -33.9022, LNG = 18.6290;

    // Give the app the pretend clock instead of the real one (@Primary = use this one first)
    @TestConfiguration
    static class Clocks {
        @Bean
        @Primary
        MutableClock testClock() {
            return new MutableClock(MONDAY_7AM);
        }
    }

    // The parts of the app the tests use (Spring fills these in)
    @Autowired MutableClock clock;
    @Autowired Directory directory;
    @Autowired ClockService clockService;
    @Autowired PayoutService payouts;
    @Autowired PayrollService payroll;
    @Autowired Ledger ledger;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired MockMvc mvc;
    @Autowired MvuzoProperties props;

    // Set up fresh for each test: a new employer, its key and its site
    final Random random = new Random();
    UUID employerId;
    String apiKey;
    Directory.Site site;

    // Runs before every test: reset the clock and make a new employer (50% early-pay limit, R10 fee,
    // R50 minimum) with one site, so tests never share data
    @BeforeEach
    void employer() {
        clock.set(MONDAY_7AM);
        var created = directory.createEmployer("Test Co " + UUID.randomUUID(), new BigDecimal("0.5000"),
                new BigDecimal("10.00"), new BigDecimal("50.00"));
        employerId = created.value().id();
        apiKey = created.secret();
        site = directory.createSite(employerId, "Yard", LAT, LNG, 150);
    }

    // Runs after every test: whatever happened, the whole ledger must still add up to exactly 0
    @AfterEach
    void ledgerStillBalances() {
        assertThat(ledger.grandTotal()).isEqualByComparingTo("0");
    }

    // A new worker on this hourly rate, with a random name
    Directory.Worker worker(String rate) {
        return directory.createWorker(employerId, "Worker " + random.nextInt(100000), new BigDecimal(rate),
                new BigDecimal("160"), LocalDate.of(1990, 4, 1), "Capitec", "1234").value();
    }

    // A unique pretend photo: random bytes that start like a JPEG
    String selfie() {
        byte[] b = new byte[1500];
        random.nextBytes(b);
        b[0] = (byte) 0xFF; b[1] = (byte) 0xD8; b[2] = (byte) 0xFF;
        return Base64.getEncoder().encodeToString(b);
    }

    // A clock-in from about 33 m from the site's centre, with a good GPS reading (10 m)
    ClockRequest onSite() {
        return new ClockRequest(site.id(), LAT + 0.0003, LNG, 10.0, selfie());
    }

    /** A full 9-hour shift starting at the given instant. */
    void shift(Directory.Worker w, Instant start) {
        assertThat(clockService.clockIn(w.id(), onSite(), start).accepted()).isTrue();
        assertThat(clockService.clockOut(w.id(), onSite(), start.plus(Duration.ofHours(9))).accepted()).isTrue();
    }

    @Test
    // A 9-hour shift at R40 an hour is paid correctly and recorded in the ledger
    void aVerifiedShiftBecomesNetPayInTheLedger() {
        Directory.Worker w = worker("40.00");
        clockService.clockIn(w.id(), onSite(), MONDAY_7AM);
        var out = clockService.clockOut(w.id(), onSite(), MONDAY_7AM.plus(Duration.ofHours(9)));

        // 9 x R40 = R360; no tax at this pay; 1% UIF = R3.60; R356.40 left
        assertThat(out.accepted()).isTrue();
        assertThat(out.pay().gross()).isEqualByComparingTo("360.00");
        assertThat(out.pay().paye()).isEqualByComparingTo("0.00");   // under the tax threshold
        assertThat(out.pay().uif()).isEqualByComparingTo("3.60");
        assertThat(out.pay().net()).isEqualByComparingTo("356.40");
        // The worker is owed their net pay: a credit balance on their wages payable account
        assertThat(ledger.balance(Ledger.wagesPayable(w.id()))).isEqualByComparingTo("-356.40");
        // Employee and employer UIF both owed to the fund
        assertThat(ledger.balance(Ledger.uifPayable(employerId))).isEqualByComparingTo("-7.20");
    }

    @Test
    // Clock-ins from too far away, or with a poor GPS reading, are refused, but still written down
    void clockInFromOutsideTheSiteIsRejectedAndRecorded() {
        Directory.Worker w = worker("40.00");
        // About 2.4 km from the site: refused, and the message says how far away they are
        var far = clockService.clockIn(w.id(), new ClockRequest(site.id(), -33.8840, 18.6420, 12.0, selfie()));
        assertThat(far.accepted()).isFalse();
        assertThat(far.reason()).contains("You are").contains("within 150m");

        // At the site but with a GPS reading only good to 400 m: refused
        var blurry = clockService.clockIn(w.id(), new ClockRequest(site.id(), LAT, LNG, 400.0, selfie()));
        assertThat(blurry.accepted()).isFalse();
        assertThat(blurry.reason()).contains("not accurate enough");

        // Both attempts are on record, and no shift was started
        Integer rejected = jdbc.queryForObject(
                "select count(*) from clock_event where worker_id = ? and not accepted", Integer.class, w.id());
        Integer sessions = jdbc.queryForObject(
                "select count(*) from work_session where worker_id = ?", Integer.class, w.id());
        assertThat(rejected).isEqualTo(2);
        assertThat(sessions).isZero();
    }

    @Test
    // Clocking out with the same photo used to clock in is refused, so an old photo can't be reused
    void theSameSelfieCannotBeUsedTwice() {
        Directory.Worker w = worker("40.00");
        String photo = selfie();
        clockService.clockIn(w.id(), new ClockRequest(site.id(), LAT, LNG, 10.0, photo), MONDAY_7AM);
        var out = clockService.clockOut(w.id(), new ClockRequest(site.id(), LAT, LNG, 10.0, photo),
                MONDAY_7AM.plus(Duration.ofHours(8)));
        assertThat(out.accepted()).isFalse();
        assertThat(out.reason()).contains("already used");
    }

    @Test
    // Early pay stays within the limit, and repeating a request never pays twice
    void payoutsAreLimitedAndIdempotent() {
        Directory.Worker w = worker("40.00");
        // Two shifts, then move the clock to after the second one
        shift(w, MONDAY_7AM.minus(Duration.ofDays(1)));
        shift(w, MONDAY_7AM);
        clock.set(MONDAY_7AM.plus(Duration.ofHours(10)));

        // Two shifts of R356.40 net = R712.80; half of that can be taken now
        var balance = payouts.balance(w.id());
        assertThat(balance.earnedNet()).isEqualByComparingTo("712.80");
        assertThat(balance.available()).isEqualByComparingTo("356.40"); // 50% of net earned

        // Ask for R300 with request id key-1, then ask again with the same id:
        // the second answer is the same payout, and the ledger recorded it only once
        var first = payouts.request(w.id(), new BigDecimal("300.00"), "key-1");
        assertThat(first.replayed()).isFalse();
        var again = payouts.request(w.id(), new BigDecimal("300.00"), "key-1");
        assertThat(again.replayed()).isTrue();
        assertThat(again.payout().id()).isEqualTo(first.payout().id());
        Integer journals = jdbc.queryForObject(
                "select count(*) from journal where kind = 'PAYOUT_REQUESTED' and ref_id = ?",
                Integer.class, first.payout().id());
        assertThat(journals).isEqualTo(1);

        // The same id with a different amount is refused
        assertThatThrownBy(() -> payouts.request(w.id(), new BigDecimal("100.00"), "key-1"))
                .isInstanceOf(ApiException.class).hasMessageContaining("different amount");
        // R356.40 - R310 taken (R300 + R10 fee) = R46.40 left, so R50 + R10 fee is too much
        assertThatThrownBy(() -> payouts.request(w.id(), new BigDecimal("50.00"), "key-2"))
                .isInstanceOf(ApiException.class).hasMessageContaining("up to R36.40");
        assertThat(payouts.balance(w.id()).available()).isEqualByComparingTo("46.40");
    }

    @Test
    // Six requests at exactly the same moment still can't take more than the limit
    void parallelRequestsCannotOverdraw() throws Exception {
        Directory.Worker w = worker("40.00");
        shift(w, MONDAY_7AM); // net 356.40, so the limit is 178.20
        clock.set(MONDAY_7AM.plus(Duration.ofHours(10)));

        // Six threads, each asking for R50 at the same time; count how many succeed
        ExecutorService pool = Executors.newFixedThreadPool(6);
        AtomicInteger ok = new AtomicInteger();
        List<Future<?>> futures = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            String key = "parallel-" + i;
            futures.add(pool.submit((Callable<Void>) () -> {
                try {
                    payouts.request(w.id(), new BigDecimal("50.00"), key); // R60 with the fee
                    ok.incrementAndGet();
                } catch (ApiException expected) {
                    // insufficient earned wages
                }
                return null;
            }));
        }
        // Wait for all six to finish
        for (Future<?> f : futures) f.get();
        pool.shutdown();

        assertThat(ok.get()).isEqualTo(2); // 2 x R60 = R120 fits; a third would make R180 > R178.20
        assertThat(payouts.balance(w.id()).alreadyTaken()).isEqualByComparingTo("120.00");
    }

    @Test
    // The bank's messages about payments: signed ones are accepted once, and failed payments are reversed
    void settlementAndFailureWebhooks() throws Exception {
        Directory.Worker w = worker("40.00");
        shift(w, MONDAY_7AM);
        clock.set(MONDAY_7AM.plus(Duration.ofHours(10)));

        // Send two payouts to the pretend bank
        var paid = payouts.dispatch(payouts.request(w.id(), new BigDecimal("100.00"), "a").payout().id());
        var failed = payouts.dispatch(payouts.request(w.id(), new BigDecimal("50.00"), "b").payout().id());
        assertThat(paid.providerRef()).startsWith("fake_");

        // The bank's message: "this payment arrived"
        String body = "{\"providerRef\":\"" + paid.providerRef() + "\",\"status\":\"SETTLED\"}";
        // With a wrong signature: refused (401)
        mvc.perform(post("/webhooks/payouts").contentType(MediaType.APPLICATION_JSON).content(body)
                        .header("X-Mvuzo-Signature", "0".repeat(64)))
                .andExpect(status().isUnauthorized());
        // With the right signature: applied
        mvc.perform(post("/webhooks/payouts").contentType(MediaType.APPLICATION_JSON).content(body)
                        .header("X-Mvuzo-Signature", WebhookSignature.sign("test-secret", body)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.result").value("applied"));
        // Providers retry: the same event again changes nothing
        mvc.perform(post("/webhooks/payouts").contentType(MediaType.APPLICATION_JSON).content(body)
                        .header("X-Mvuzo-Signature", WebhookSignature.sign("test-secret", body)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.result").value("duplicate"));
        assertThat(payouts.applyProviderUpdate(paid.providerRef(), "SETTLED", null))
                .isEqualTo(PayoutService.UpdateOutcome.DUPLICATE);
        // A payment that arrived can't be turned into a failed one later
        assertThatThrownBy(() -> payouts.applyProviderUpdate(paid.providerRef(), "FAILED", "late"))
                .isInstanceOf(ApiException.class);

        // The second payment fails: it's marked failed and the money goes back
        payouts.applyProviderUpdate(failed.providerRef(), "FAILED", "Account closed");
        assertThat(payouts.find(failed.id()).status()).isEqualTo("FAILED");
        // Only the settled R100 + R10 fee is still taken; the failed one was reversed
        assertThat(payouts.balance(w.id()).alreadyTaken()).isEqualByComparingTo("110.00");
        assertThat(ledger.balance(Ledger.payoutClearing(employerId))).isEqualByComparingTo("0.00");
    }

    @Test
    // Month end: lock November, correct the tax, approve it, and download the bank file
    void monthEndPayrollPaysWhatIsLeftAndClearsTheWorkersBalance() throws Exception {
        Directory.Worker w = worker("40.00");
        // A second worker on R120 an hour
        Directory.Worker boss = directory.createWorker(employerId, "Supervisor", new BigDecimal("120.00"),
                new BigDecimal("160"), LocalDate.of(1983, 7, 18), "Nedbank", "7714").value();
        // Some shifts, and one R300 early payment that arrives
        shift(w, MONDAY_7AM.minus(Duration.ofDays(1)));
        shift(w, MONDAY_7AM);
        shift(boss, MONDAY_7AM);
        clock.set(MONDAY_7AM.plus(Duration.ofHours(10)));
        var p = payouts.dispatch(payouts.request(w.id(), new BigDecimal("300.00"), "nov").payout().id());
        payouts.applyProviderUpdate(p.providerRef(), "SETTLED", null);

        // November can't be locked while it's still November
        YearMonth nov = YearMonth.of(2026, 11);
        assertThatThrownBy(() -> payroll.lock(employerId, nov)).hasMessageContaining("has not ended");

        // Move to 1 December and lock November
        clock.set(Instant.parse("2026-12-01T08:00:00Z"));
        var run = payroll.lock(employerId, nov);
        assertThat(run.status()).isEqualTo("LOCKED");
        // The first worker is owed what's left after the early payment and its fee
        var line = run.lines().stream().filter(l -> l.workerId().equals(w.id())).findFirst().orElseThrow();
        assertThat(line.netAccrued()).isEqualByComparingTo("712.80");
        assertThat(line.netDue()).isEqualByComparingTo("402.80"); // 712.80 - 300 advance - 10 fee
        var bossLine = run.lines().stream().filter(l -> l.workerId().equals(boss.id())).findFirst().orElseThrow();
        // One shift in the month is far below the tax threshold, so the PAYE withheld is refunded
        assertThat(bossLine.payeEstimated()).isEqualByComparingTo("110.87");
        assertThat(bossLine.payeFinal()).isEqualByComparingTo("0.00");
        assertThat(bossLine.netDue()).isEqualByComparingTo("1069.20"); // 958.33 + 110.87

        // Early pay now comes from December, where nothing has been earned yet
        assertThatThrownBy(() -> payouts.request(w.id(), new BigDecimal("60.00"), "too-late"))
                .isInstanceOf(ApiException.class); // nothing earned in December yet

        // Approve: both workers are now owed nothing
        payroll.approve(employerId, nov);
        assertThat(ledger.balance(Ledger.wagesPayable(w.id()))).isEqualByComparingTo("0.00");
        assertThat(ledger.balance(Ledger.wagesPayable(boss.id()))).isEqualByComparingTo("0.00");

        // The bank file has both payments, and a month can't be approved twice
        mvc.perform(get("/api/employer/payroll/2026-11/bank-file").header("X-Api-Key", apiKey))
                .andExpect(status().isOk())
                .andExpect(result -> assertThat(result.getResponse().getContentAsString())
                        .contains("402.80").contains("1069.20").contains("MVUZO SALARY 2026-11"));
        assertThatThrownBy(() -> payroll.approve(employerId, nov)).hasMessageContaining("already approved");
    }

    @Test
    // The database itself protects the ledger, even from code that skips the app's checks
    void theDatabaseRefusesUnbalancedOrEditedJournals() {
        // A journal of +10 and -9 doesn't add up to 0, so the database refuses to save it.
        // (This is the "does not balance" ERROR you see in the test output: it's expected.)
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> {
            UUID j = jdbc.queryForObject("insert into journal(kind, ref_id, memo) values ('X', ?, 'bad') returning id",
                    UUID.class, UUID.randomUUID());
            jdbc.update("insert into ledger_account(code, kind) values ('test:a', 'ASSET') on conflict do nothing");
            jdbc.update("insert into ledger_account(code, kind) values ('test:b', 'ASSET') on conflict do nothing");
            jdbc.update("insert into posting(journal_id, account_code, amount) values (?, 'test:a', 10)", j);
            jdbc.update("insert into posting(journal_id, account_code, amount) values (?, 'test:b', -9)", j);
        })).rootCause().hasMessageContaining("does not balance");

        // Ledger entries can't be changed or deleted once saved
        Directory.Worker w = worker("40.00");
        shift(w, MONDAY_7AM);
        assertThatThrownBy(() -> jdbc.update("update posting set amount = amount * 2 where account_code = ?",
                Ledger.wagesPayable(w.id()))).rootCause().hasMessageContaining("append-only");
        assertThatThrownBy(() -> jdbc.update("delete from posting where account_code = ?",
                Ledger.wagesPayable(w.id()))).rootCause().hasMessageContaining("append-only");
    }

    @Test
    // Every address needs the right key
    void apiNeedsTheRightKeys() throws Exception {
        // No key, or a wrong key: 401. The right key: the dashboard.
        mvc.perform(get("/api/employer/dashboard")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/employer/dashboard").header("X-Api-Key", "emp_wrong")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/employer/dashboard").header("X-Api-Key", apiKey))
                .andExpect(status().isOk()).andExpect(jsonPath("$.ledger.balanced").value(true));
        // The worker app needs a worker token
        mvc.perform(get("/api/worker/balance")).andExpect(status().isUnauthorized());

        var created = directory.createWorker(employerId, "Token Test", new BigDecimal("40.00"), new BigDecimal("160"),
                LocalDate.of(1990, 1, 1), "FNB", "4321");
        mvc.perform(get("/api/worker/balance").header("Authorization", "Bearer " + created.secret()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.period").value("2026-11"));
        // Asking for money without a request id is refused (400)
        mvc.perform(post("/api/worker/payouts").header("Authorization", "Bearer " + created.secret())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"amount\": 100}"))
                .andExpect(status().isBadRequest()); // no Idempotency-Key
    }
}
