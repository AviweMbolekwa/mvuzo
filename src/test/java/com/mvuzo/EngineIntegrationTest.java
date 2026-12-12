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

@SpringBootTest(properties = {
        "mvuzo.embedded-db.enabled=true",
        "mvuzo.embedded-db.persistent=false",
        "mvuzo.seed-demo=false",
        "mvuzo.fake-provider.auto-settle=false",
        "mvuzo.storage-dir=target/test-selfies",
        "mvuzo.webhook-secret=test-secret"
})
@AutoConfigureMockMvc
class EngineIntegrationTest {

    /** 10 Nov 2026, 07:00 in South Africa */
    static final Instant MONDAY_7AM = Instant.parse("2026-11-10T05:00:00Z");
    static final double LAT = -33.9022, LNG = 18.6290;

    @TestConfiguration
    static class Clocks {
        @Bean
        @Primary
        MutableClock testClock() {
            return new MutableClock(MONDAY_7AM);
        }
    }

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

    final Random random = new Random();
    UUID employerId;
    String apiKey;
    Directory.Site site;

    @BeforeEach
    void employer() {
        clock.set(MONDAY_7AM);
        var created = directory.createEmployer("Test Co " + UUID.randomUUID(), new BigDecimal("0.5000"),
                new BigDecimal("10.00"), new BigDecimal("50.00"));
        employerId = created.value().id();
        apiKey = created.secret();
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

    String selfie() {
        byte[] b = new byte[1500];
        random.nextBytes(b);
        b[0] = (byte) 0xFF; b[1] = (byte) 0xD8; b[2] = (byte) 0xFF;
        return Base64.getEncoder().encodeToString(b);
    }

    ClockRequest onSite() {
        return new ClockRequest(site.id(), LAT + 0.0003, LNG, 10.0, selfie());
    }

    /** A full 9-hour shift starting at the given instant. */
    void shift(Directory.Worker w, Instant start) {
        assertThat(clockService.clockIn(w.id(), onSite(), start).accepted()).isTrue();
        assertThat(clockService.clockOut(w.id(), onSite(), start.plus(Duration.ofHours(9))).accepted()).isTrue();
    }

    @Test
    void aVerifiedShiftBecomesNetPayInTheLedger() {
        Directory.Worker w = worker("40.00");
        clockService.clockIn(w.id(), onSite(), MONDAY_7AM);
        var out = clockService.clockOut(w.id(), onSite(), MONDAY_7AM.plus(Duration.ofHours(9)));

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
    void clockInFromOutsideTheSiteIsRejectedAndRecorded() {
        Directory.Worker w = worker("40.00");
        var far = clockService.clockIn(w.id(), new ClockRequest(site.id(), -33.8840, 18.6420, 12.0, selfie()));
        assertThat(far.accepted()).isFalse();
        assertThat(far.reason()).contains("You are").contains("within 150m");

        var blurry = clockService.clockIn(w.id(), new ClockRequest(site.id(), LAT, LNG, 400.0, selfie()));
        assertThat(blurry.accepted()).isFalse();
        assertThat(blurry.reason()).contains("not accurate enough");

        Integer rejected = jdbc.queryForObject(
                "select count(*) from clock_event where worker_id = ? and not accepted", Integer.class, w.id());
        Integer sessions = jdbc.queryForObject(
                "select count(*) from work_session where worker_id = ?", Integer.class, w.id());
        assertThat(rejected).isEqualTo(2);
        assertThat(sessions).isZero();
    }

    @Test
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
    void payoutsAreLimitedAndIdempotent() {
        Directory.Worker w = worker("40.00");
        shift(w, MONDAY_7AM.minus(Duration.ofDays(1)));
        shift(w, MONDAY_7AM);
        clock.set(MONDAY_7AM.plus(Duration.ofHours(10)));

        var balance = payouts.balance(w.id());
        assertThat(balance.earnedNet()).isEqualByComparingTo("712.80");
        assertThat(balance.available()).isEqualByComparingTo("356.40"); // 50% of net earned

        var first = payouts.request(w.id(), new BigDecimal("300.00"), "key-1");
        assertThat(first.replayed()).isFalse();
        var again = payouts.request(w.id(), new BigDecimal("300.00"), "key-1");
        assertThat(again.replayed()).isTrue();
        assertThat(again.payout().id()).isEqualTo(first.payout().id());
        Integer journals = jdbc.queryForObject(
                "select count(*) from journal where kind = 'PAYOUT_REQUESTED' and ref_id = ?",
                Integer.class, first.payout().id());
        assertThat(journals).isEqualTo(1);

        assertThatThrownBy(() -> payouts.request(w.id(), new BigDecimal("100.00"), "key-1"))
                .isInstanceOf(ApiException.class).hasMessageContaining("different amount");
        assertThatThrownBy(() -> payouts.request(w.id(), new BigDecimal("50.00"), "key-2"))
                .isInstanceOf(ApiException.class).hasMessageContaining("up to R36.40");
        assertThat(payouts.balance(w.id()).available()).isEqualByComparingTo("46.40");
    }

    @Test
    void parallelRequestsCannotOverdraw() throws Exception {
        Directory.Worker w = worker("40.00");
        shift(w, MONDAY_7AM); // net 356.40, so the limit is 178.20
        clock.set(MONDAY_7AM.plus(Duration.ofHours(10)));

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
        for (Future<?> f : futures) f.get();
        pool.shutdown();

        assertThat(ok.get()).isEqualTo(2); // 2 x R60 = R120 fits; a third would make R180 > R178.20
        assertThat(payouts.balance(w.id()).alreadyTaken()).isEqualByComparingTo("120.00");
    }

    @Test
    void settlementAndFailureWebhooks() throws Exception {
        Directory.Worker w = worker("40.00");
        shift(w, MONDAY_7AM);
        clock.set(MONDAY_7AM.plus(Duration.ofHours(10)));

        var paid = payouts.dispatch(payouts.request(w.id(), new BigDecimal("100.00"), "a").payout().id());
        var failed = payouts.dispatch(payouts.request(w.id(), new BigDecimal("50.00"), "b").payout().id());
        assertThat(paid.providerRef()).startsWith("fake_");

        String body = "{\"providerRef\":\"" + paid.providerRef() + "\",\"status\":\"SETTLED\"}";
        mvc.perform(post("/webhooks/payouts").contentType(MediaType.APPLICATION_JSON).content(body)
                        .header("X-Mvuzo-Signature", "0".repeat(64)))
                .andExpect(status().isUnauthorized());
        mvc.perform(post("/webhooks/payouts").contentType(MediaType.APPLICATION_JSON).content(body)
                        .header("X-Mvuzo-Signature", WebhookSignature.sign("test-secret", body)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.result").value("applied"));
        // Providers retry: the same event again changes nothing
        mvc.perform(post("/webhooks/payouts").contentType(MediaType.APPLICATION_JSON).content(body)
                        .header("X-Mvuzo-Signature", WebhookSignature.sign("test-secret", body)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.result").value("duplicate"));
        assertThat(payouts.applyProviderUpdate(paid.providerRef(), "SETTLED", null))
                .isEqualTo(PayoutService.UpdateOutcome.DUPLICATE);
        assertThatThrownBy(() -> payouts.applyProviderUpdate(paid.providerRef(), "FAILED", "late"))
                .isInstanceOf(ApiException.class);

        payouts.applyProviderUpdate(failed.providerRef(), "FAILED", "Account closed");
        assertThat(payouts.find(failed.id()).status()).isEqualTo("FAILED");
        // Only the settled R100 + R10 fee is still taken; the failed one was reversed
        assertThat(payouts.balance(w.id()).alreadyTaken()).isEqualByComparingTo("110.00");
        assertThat(ledger.balance(Ledger.payoutClearing(employerId))).isEqualByComparingTo("0.00");
    }

    @Test
    void monthEndPayrollPaysWhatIsLeftAndClearsTheWorkersBalance() throws Exception {
        Directory.Worker w = worker("40.00");
        Directory.Worker boss = directory.createWorker(employerId, "Supervisor", new BigDecimal("120.00"),
                new BigDecimal("160"), LocalDate.of(1983, 7, 18), "Nedbank", "7714").value();
        shift(w, MONDAY_7AM.minus(Duration.ofDays(1)));
        shift(w, MONDAY_7AM);
        shift(boss, MONDAY_7AM);
        clock.set(MONDAY_7AM.plus(Duration.ofHours(10)));
        var p = payouts.dispatch(payouts.request(w.id(), new BigDecimal("300.00"), "nov").payout().id());
        payouts.applyProviderUpdate(p.providerRef(), "SETTLED", null);

        YearMonth nov = YearMonth.of(2026, 11);
        assertThatThrownBy(() -> payroll.lock(employerId, nov)).hasMessageContaining("has not ended");

        clock.set(Instant.parse("2026-12-01T08:00:00Z"));
        var run = payroll.lock(employerId, nov);
        assertThat(run.status()).isEqualTo("LOCKED");
        var line = run.lines().stream().filter(l -> l.workerId().equals(w.id())).findFirst().orElseThrow();
        assertThat(line.netAccrued()).isEqualByComparingTo("712.80");
        assertThat(line.netDue()).isEqualByComparingTo("402.80"); // 712.80 - 300 advance - 10 fee
        var bossLine = run.lines().stream().filter(l -> l.workerId().equals(boss.id())).findFirst().orElseThrow();
        // One shift in the month is far below the tax threshold, so the PAYE withheld is refunded
        assertThat(bossLine.payeEstimated()).isEqualByComparingTo("110.87");
        assertThat(bossLine.payeFinal()).isEqualByComparingTo("0.00");
        assertThat(bossLine.netDue()).isEqualByComparingTo("1069.20"); // 958.33 + 110.87

        assertThatThrownBy(() -> payouts.request(w.id(), new BigDecimal("60.00"), "too-late"))
                .isInstanceOf(ApiException.class); // nothing earned in December yet

        payroll.approve(employerId, nov);
        assertThat(ledger.balance(Ledger.wagesPayable(w.id()))).isEqualByComparingTo("0.00");
        assertThat(ledger.balance(Ledger.wagesPayable(boss.id()))).isEqualByComparingTo("0.00");

        mvc.perform(get("/api/employer/payroll/2026-11/bank-file").header("X-Api-Key", apiKey))
                .andExpect(status().isOk())
                .andExpect(result -> assertThat(result.getResponse().getContentAsString())
                        .contains("402.80").contains("1069.20").contains("MVUZO SALARY 2026-11"));
        assertThatThrownBy(() -> payroll.approve(employerId, nov)).hasMessageContaining("already approved");
    }

    @Test
    void theDatabaseRefusesUnbalancedOrEditedJournals() {
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> {
            UUID j = jdbc.queryForObject("insert into journal(kind, ref_id, memo) values ('X', ?, 'bad') returning id",
                    UUID.class, UUID.randomUUID());
            jdbc.update("insert into ledger_account(code, kind) values ('test:a', 'ASSET') on conflict do nothing");
            jdbc.update("insert into ledger_account(code, kind) values ('test:b', 'ASSET') on conflict do nothing");
            jdbc.update("insert into posting(journal_id, account_code, amount) values (?, 'test:a', 10)", j);
            jdbc.update("insert into posting(journal_id, account_code, amount) values (?, 'test:b', -9)", j);
        })).rootCause().hasMessageContaining("does not balance");

        Directory.Worker w = worker("40.00");
        shift(w, MONDAY_7AM);
        assertThatThrownBy(() -> jdbc.update("update posting set amount = amount * 2 where account_code = ?",
                Ledger.wagesPayable(w.id()))).rootCause().hasMessageContaining("append-only");
        assertThatThrownBy(() -> jdbc.update("delete from posting where account_code = ?",
                Ledger.wagesPayable(w.id()))).rootCause().hasMessageContaining("append-only");
    }

    @Test
    void apiNeedsTheRightKeys() throws Exception {
        mvc.perform(get("/api/employer/dashboard")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/employer/dashboard").header("X-Api-Key", "emp_wrong")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/employer/dashboard").header("X-Api-Key", apiKey))
                .andExpect(status().isOk()).andExpect(jsonPath("$.ledger.balanced").value(true));
        mvc.perform(get("/api/worker/balance")).andExpect(status().isUnauthorized());

        var created = directory.createWorker(employerId, "Token Test", new BigDecimal("40.00"), new BigDecimal("160"),
                LocalDate.of(1990, 1, 1), "FNB", "4321");
        mvc.perform(get("/api/worker/balance").header("Authorization", "Bearer " + created.secret()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.period").value("2026-11"));
        mvc.perform(post("/api/worker/payouts").header("Authorization", "Bearer " + created.secret())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"amount\": 100}"))
                .andExpect(status().isBadRequest()); // no Idempotency-Key
    }
}
