package com.mvuzo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mvuzo.common.ApiException;
import com.mvuzo.employer.Directory;
import com.mvuzo.funding.FundingService;
import com.mvuzo.funding.FundingService.Facility;
import com.mvuzo.funding.FundingService.Statement;
import com.mvuzo.funding.FundingService.Stop;
import com.mvuzo.funding.RepaymentService;
import com.mvuzo.ledger.Ledger;
import com.mvuzo.payout.PayoutService;
import com.mvuzo.payout.PayoutService.Payout;
import com.mvuzo.payout.PayoutService.UpdateOutcome;
import com.mvuzo.payout.WebhookSignature;
import com.mvuzo.payroll.PayrollService;
import com.mvuzo.payroll.PayslipService;
import com.mvuzo.work.ClockService;
import com.mvuzo.work.ClockService.ClockRequest;
import java.math.BigDecimal;
import java.net.URI;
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
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

// Lenders paying for early pay: accounts, offers, limits, repayments and the stop when one is late
@SpringBootTest(properties = {
        "mvuzo.embedded-db.enabled=true",
        "mvuzo.embedded-db.persistent=false",
        "mvuzo.seed-demo=false",
        "mvuzo.fake-provider.auto-settle=false",
        "mvuzo.storage-dir=target/test-selfies",
        "mvuzo.webhook-secret=test-secret",
        "mvuzo.lender-sign-up=true",
        "mvuzo.staff-key=test-staff-key"
})
@AutoConfigureMockMvc
class LenderFundingTest {

    // 10 November 2026, 07:00 in South Africa
    static final Instant START = Instant.parse("2026-11-10T05:00:00Z");
    static final YearMonth NOVEMBER = YearMonth.of(2026, 11);
    static final double LAT = -33.9022, LNG = 18.6290;

    @TestConfiguration
    static class Clocks {
        @Bean
        @Primary
        MutableClock testClock() {
            return new MutableClock(START);
        }
    }

    @Autowired MutableClock clock;
    @Autowired Directory directory;
    @Autowired ClockService clockService;
    @Autowired PayoutService payouts;
    @Autowired PayrollService payroll;
    @Autowired PayslipService payslips;
    @Autowired FundingService funding;
    @Autowired RepaymentService repayments;
    @Autowired Ledger ledger;
    @Autowired JdbcTemplate jdbc;
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;

    final Random random = new Random();
    UUID employerId;
    String employerKey;
    Directory.Site site;

    // Before each test: 10 November, and a new employer (50% early pay, its own fee R10)
    @BeforeEach
    void employer() {
        clock.set(START);
        var created = directory.createEmployer("Test Co " + UUID.randomUUID(), new BigDecimal("0.5000"),
                new BigDecimal("10.00"), new BigDecimal("50.00"));
        employerId = created.value().id();
        employerKey = created.secret();
        site = directory.createSite(employerId, "Yard", LAT, LNG, 150);
    }

    // After each test: the whole ledger still adds up to exactly 0
    @AfterEach
    void ledgerStillBalances() {
        assertThat(ledger.grandTotal()).isEqualByComparingTo("0");
    }

    // ---------- helpers ----------

    // A worker on R40 an hour who has already worked this many 9-hour shifts (each is R356.40 after UIF)
    Directory.Worker worker(String name, int shifts) {
        Directory.Worker w = directory.createWorker(employerId, name, new BigDecimal("40.00"), new BigDecimal("160"),
                LocalDate.of(1990, 4, 1), "Capitec", "1234").value();
        for (int i = shifts; i > 0; i--) {
            Instant in = clock.instant().minus(Duration.ofDays(i));
            assertThat(clockService.clockIn(w.id(), onSite(), in).accepted()).isTrue();
            assertThat(clockService.clockOut(w.id(), onSite(), in.plus(Duration.ofHours(9))).accepted()).isTrue();
        }
        return w;
    }

    // A good clock-in with a photo that's never been used
    ClockRequest onSite() {
        byte[] b = new byte[1500];
        random.nextBytes(b);
        b[0] = (byte) 0xFF; b[1] = (byte) 0xD8; b[2] = (byte) 0xFF;
        return new ClockRequest(site.id(), LAT, LNG, 10.0, Base64.getEncoder().encodeToString(b));
    }

    // A lender whose registration has been checked
    Directory.Created<FundingService.Lender> verifiedLender() {
        var lender = funding.createLender("Lender " + UUID.randomUUID(), "TEST-" + UUID.randomUUID(), "a@example.com");
        funding.setStatus(lender.value().id(), "VERIFIED");
        return lender;
    }

    // An agreement with a new lender: this limit, R8 a payout, repaid by the 5th
    Facility agreement(String limit) {
        funding.setSeeking(employerId, true);
        Facility offer = funding.offer(verifiedLender().value().id(), employerId, new BigDecimal(limit), new BigDecimal("8.00"), 5);
        return funding.accept(employerId, offer.id());
    }

    // Ask for early pay under an agreement and send it to the bank
    Payout take(Directory.Worker w, String amount, UUID agreed) {
        return payouts.dispatch(payouts.request(w.id(), new BigDecimal(amount), "k-" + UUID.randomUUID(), agreed).payout().id());
    }

    // The same, and the bank confirms it
    Payout takeAndSettle(Directory.Worker w, String amount, UUID agreed) {
        Payout p = take(w, amount, agreed);
        payouts.applyProviderUpdate(p.providerRef(), "SETTLED", null);
        return p;
    }

    // The bank's answer about the latest repayment under an agreement
    void bankSaysRepayment(UUID facilityId, String status) {
        String ref = jdbc.queryForObject(
                "select provider_ref from repayment where facility_id = ? order by created_at desc, status limit 1",
                String.class, facilityId);
        assertThat(repayments.applyProviderUpdate(ref, status, "Not enough money")).isEqualTo(UpdateOutcome.APPLIED);
    }

    // The current figures for one agreement, as the lender sees them
    Statement statement(Facility f) {
        return funding.statementsForLender(f.lenderId()).stream()
                .filter(s -> s.facility().id().equals(f.id())).findFirst().orElseThrow();
    }

    // Moves to this day at noon in South Africa
    void goTo(String date) {
        clock.set(Instant.parse(date + "T10:00:00Z"));
    }

    // The short error code a call fails with
    static String codeOf(Callable<?> call) throws Exception {
        try {
            call.call();
            return "no error";
        } catch (ApiException e) {
            return e.code();
        }
    }

    // ---------- tests ----------

    @Test
    // From opening an account to funding an employer, through the web addresses the pages use
    void aLenderSignsUpIsCheckedAndFundsAnEmployer() throws Exception {
        worker("Nomsa Secret", 1);
        // A number that isn't a credit provider's is refused
        mvc.perform(post("/api/lenders/sign-up").contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"X\",\"ncrNumber\":\"12345\",\"contactEmail\":\"a@example.com\"}")).andExpect(status().isBadRequest());
        // Sign up for real
        String number = "NCRCP" + (10_000_000 + random.nextInt(89_999_999));
        String form = "{\"name\":\"Good Lender\",\"ncrNumber\":\"" + number + "\",\"contactEmail\":\"a@example.com\"}";
        JsonNode signedUp = json.readTree(mvc.perform(post("/api/lenders/sign-up").contentType(MediaType.APPLICATION_JSON)
                .content(form)).andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        String key = signedUp.get("key").asText();
        UUID lenderId = UUID.fromString(signedUp.get("lender").get("id").asText());
        // One account per registration number
        mvc.perform(post("/api/lenders/sign-up").contentType(MediaType.APPLICATION_JSON).content(form)).andExpect(status().isConflict());

        // The employer agrees to be seen, but a lender who hasn't been checked sees nobody and can't offer
        funding.setSeeking(employerId, true);
        mvc.perform(get("/api/lender/dashboard").header("X-Lender-Key", key)).andExpect(status().isOk())
                .andExpect(jsonPath("$.lender.status").value("PENDING")).andExpect(jsonPath("$.applicants").isEmpty());
        String offer = "{\"employerId\":\"" + employerId + "\",\"limit\":5000,\"fee\":8,\"repayDay\":5}";
        mvc.perform(post("/api/lender/offers").header("X-Lender-Key", key).contentType(MediaType.APPLICATION_JSON).content(offer))
                .andExpect(status().isUnprocessableEntity());

        // Staff check the register and verify the lender
        mvc.perform(post("/api/staff/lenders/" + lenderId + "/status").header("X-Staff-Key", "test-staff-key")
                .contentType(MediaType.APPLICATION_JSON).content("{\"status\":\"VERIFIED\"}")).andExpect(status().isOk());

        // Now the lender sees the employer, but never a worker's name
        String page = mvc.perform(get("/api/lender/dashboard").header("X-Lender-Key", key)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(page).contains(employerId.toString()).doesNotContain("Nomsa");

        // The lender offers and the employer accepts
        JsonNode made = json.readTree(mvc.perform(post("/api/lender/offers").header("X-Lender-Key", key)
                .contentType(MediaType.APPLICATION_JSON).content(offer)).andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        mvc.perform(post("/api/employer/funding/offers/" + made.get("id").asText() + "/accept").header("X-Api-Key", employerKey))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("ACTIVE"));
        // With a lender in place, nobody else is shown this employer
        assertThat(funding.applicants(verifiedLender().value().id())).noneMatch(a -> a.employerId().equals(employerId));
    }

    @Test
    // Lender and staff addresses need their own keys, and odd spellings of an address don't get around that
    void lenderAndStaffPagesNeedTheirKeys() throws Exception {
        mvc.perform(get("/api/lender/dashboard")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/lender/dashboard").header("X-Lender-Key", employerKey)).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/staff/lenders")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/staff/lenders").header("X-Staff-Key", "wrong")).andExpect(status().isUnauthorized());
        // ";x" and %-codes are dropped when the app matches an address, but the filter sees them
        for (String path : List.of("/api/staff;x/lenders", "/api/%73taff/lenders", "/api/lender;x/dashboard", "/api/employer;x/funding")) {
            int code = mvc.perform(get(URI.create(path))).andReturn().getResponse().getStatus();
            assertThat(code).as(path).isBetween(400, 499);
        }
    }

    @Test
    // The whole life of lender-funded pay: to the worker, owed to the lender, paid back on payday
    void theLenderPaysTheWorkerAndTheEmployerPaysTheLenderBackOnPayday() {
        Directory.Worker w = worker("Worker One", 5);
        Facility f = agreement("5000.00");
        String owedToLender = Ledger.lenderPayable(employerId, f.lenderId());

        // The worker sees the lender's name and fee
        var b = payouts.balance(w.id());
        assertThat(b.funder()).isEqualTo(f.lenderName());
        assertThat(b.fee()).isEqualByComparingTo("8.00");
        takeAndSettle(w, "300.00", f.id());

        // R308 is owed to the lender. The employer's bank account wasn't touched, and the fee isn't its income.
        assertThat(ledger.balance(owedToLender)).isEqualByComparingTo("-308.00");
        assertThat(ledger.balance(Ledger.employerBank(employerId))).isEqualByComparingTo("0");
        assertThat(ledger.balance(Ledger.feeIncome(employerId))).isEqualByComparingTo("0");
        assertThat(statement(f).owed()).isEqualByComparingTo("308.00");
        assertThat(statement(f).months().get(0).state()).isEqualTo("OPEN");

        // Payday: one approval pays the worker the rest (5 x R356.40 - R308) and sends the lender R308
        goTo("2026-12-01");
        payroll.lock(employerId, NOVEMBER);
        assertThat(statement(f).months().get(0).state()).isEqualTo("DUE");
        payroll.approve(employerId, NOVEMBER);
        assertThat(statement(f).months().get(0).state()).isEqualTo("SENDING");
        assertThat(ledger.balance(owedToLender)).isEqualByComparingTo("-308.00");
        bankSaysRepayment(f.id(), "SETTLED");

        assertThat(statement(f).owed()).isEqualByComparingTo("0");
        assertThat(statement(f).months().get(0).state()).isEqualTo("REPAID");
        assertThat(ledger.balance(owedToLender)).isEqualByComparingTo("0");
        // Altogether the employer paid exactly what the worker earned after deductions
        assertThat(ledger.balance(Ledger.employerBank(employerId))).isEqualByComparingTo("-1782.00");
        assertThat(ledger.balance(Ledger.wagesPayable(w.id()))).isEqualByComparingTo("0");
        // The payslip says who the fee went to
        assertThat(payslips.forWorker(w.id(), NOVEMBER).deductions())
                .anyMatch(d -> d.toString().contains(f.lenderName()));
    }

    @Test
    // When the worker's bank refuses, nobody owes the lender anything, not even the fee
    void aRefusedPayoutLeavesNoDebt() {
        Directory.Worker w = worker("Worker One", 5);
        Facility f = agreement("5000.00");
        BigDecimal before = payouts.balance(w.id()).available();
        Payout p = take(w, "300.00", f.id());
        payouts.applyProviderUpdate(p.providerRef(), "FAILED", "Account closed");
        assertThat(statement(f).owed()).isEqualByComparingTo("0");
        assertThat(ledger.balance(Ledger.lenderPayable(employerId, f.lenderId()))).isEqualByComparingTo("0");
        assertThat(payouts.balance(w.id()).available()).isEqualByComparingTo(before);
    }

    @Test
    // Nothing is paid until the worker has agreed to the funder and fee that apply now
    void theWorkerMustHaveAgreedToThisFunder() throws Exception {
        Directory.Worker w = worker("Worker One", 5);
        Facility f = agreement("5000.00");
        // The app still showed the employer's terms
        assertThat(codeOf(() -> take(w, "100.00", null))).isEqualTo("terms_changed");
        Payout p = take(w, "100.00", f.id());
        assertThat(p.facilityId()).isEqualTo(f.id());

        // The other way around: the agreement ended while the app was open
        funding.end(employerId);
        assertThat(codeOf(() -> take(w, "100.00", f.id()))).isEqualTo("terms_changed");
        // The employer pays again, with its own R10 fee; the lender is still owed for the first payout
        assertThat(take(w, "100.00", null).fee()).isEqualByComparingTo("10.00");
        assertThat(statement(f).owed()).isEqualByComparingTo("108.00");
    }

    @Test
    // Ten workers ask at the same moment and only as many as fit in the lender's limit are paid
    void workersTogetherCannotPassTheLendersLimit() throws Exception {
        List<Directory.Worker> team = new ArrayList<>();
        for (int i = 0; i < 10; i++) team.add(worker("Worker " + i, 3));
        // R500 limit and R108 a time: room for four
        Facility f = agreement("500.00");
        List<Callable<String>> asks = new ArrayList<>();
        for (Directory.Worker w : team) asks.add(() -> codeOf(() -> take(w, "100.00", f.id())));
        ExecutorService pool = Executors.newFixedThreadPool(10);
        int paid = 0;
        try {
            for (Future<String> answer : pool.invokeAll(asks)) if (answer.get().equals("no error")) paid++;
        } finally {
            pool.shutdown();
        }
        assertThat(paid).isEqualTo(4);
        assertThat(statement(f).owed()).isEqualByComparingTo("432.00");
        // A fifth worker can take what's left, R68 less the R8 fee, and then it's finished for everybody
        Directory.Worker next = team.stream().filter(w -> payouts.forWorker(w.id(), 1).isEmpty()).findFirst().orElseThrow();
        assertThat(payouts.balance(next.id()).available()).isEqualByComparingTo("68.00");
        take(next, "60.00", f.id());
        assertThat(statement(f).stop()).isEqualTo(Stop.LIMIT_REACHED);
        assertThat(payouts.balance(next.id()).paused()).contains("reached its limit");
    }

    @Test
    // Not paying the lender by the due date stops early pay, even if payroll was never run, until it's paid
    void aLateRepaymentStopsEarlyPayUntilItIsPaid() throws Exception {
        Directory.Worker w = worker("Worker One", 5);
        Facility f = agreement("5000.00");
        takeAndSettle(w, "300.00", f.id());

        // December: new earnings. On the 5th, the due date itself, early pay still works.
        goTo("2026-12-05");
        shiftDaysAgo(w, 2);
        shiftDaysAgo(w, 1);
        assertThat(statement(f).stop()).isNull();
        assertThat(payouts.balance(w.id()).available()).isPositive();

        // On the 6th it stops. The worker isn't told about the employer's debt, and essentials still work.
        goTo("2026-12-06");
        assertThat(statement(f).stop()).isEqualTo(Stop.REPAYMENT_LATE);
        assertThat(statement(f).months()).anyMatch(m -> m.state().equals("LATE"));
        assertThat(codeOf(() -> take(w, "100.00", f.id()))).isEqualTo("early_pay_paused");
        assertThat(payouts.balance(w.id()).paused()).contains("paused").doesNotContainIgnoringCase("late");
        payouts.buyEssential(w.id(), "AIRTIME", "MTN", "0820000000", new BigDecimal("50.00"), "air-" + UUID.randomUUID());

        // Changing lender doesn't get around it
        funding.end(employerId);
        funding.setSeeking(employerId, true);
        Facility other = funding.offer(verifiedLender().value().id(), employerId, new BigDecimal("5000"), BigDecimal.ZERO, 5);
        assertThat(codeOf(() -> funding.accept(employerId, other.id()))).isEqualTo("repayment_late");

        // A repayment that fails leaves it late; one that arrives clears it
        repayments.repay(employerId, f.id(), NOVEMBER);
        bankSaysRepayment(f.id(), "FAILED");
        assertThat(funding.isLate(employerId)).isTrue();
        repayments.repay(employerId, f.id(), NOVEMBER);
        assertThat(codeOf(() -> repayments.repay(employerId, f.id(), NOVEMBER))).isEqualTo("already_repaid");
        String ref = jdbc.queryForObject("select provider_ref from repayment where facility_id = ? and status = 'PENDING'",
                String.class, f.id());
        repayments.applyProviderUpdate(ref, "SETTLED", null);
        // The bank saying it twice changes nothing
        assertThat(repayments.applyProviderUpdate(ref, "SETTLED", null)).isEqualTo(UpdateOutcome.DUPLICATE);
        assertThat(funding.isLate(employerId)).isFalse();
        assertThat(ledger.balance(Ledger.lenderPayable(employerId, f.lenderId()))).isEqualByComparingTo("0");
        assertThat(funding.accept(employerId, other.id()).status()).isEqualTo("ACTIVE");

        // Approving November's payroll now doesn't pay the first lender a second time
        payroll.lock(employerId, NOVEMBER);
        payroll.approve(employerId, NOVEMBER);
        assertThat(jdbc.queryForObject("select count(*) from repayment where facility_id = ? and status <> 'FAILED'",
                Integer.class, f.id())).isEqualTo(1);
    }

    // A 9-hour shift that started this many days ago
    void shiftDaysAgo(Directory.Worker w, int days) {
        Instant in = clock.instant().minus(Duration.ofDays(days));
        assertThat(clockService.clockIn(w.id(), onSite(), in).accepted()).isTrue();
        assertThat(clockService.clockOut(w.id(), onSite(), in.plus(Duration.ofHours(9))).accepted()).isTrue();
    }

    @Test
    // The lender can pause new payouts, and a suspended lender's money stops too
    void aLenderCanPauseAndASuspendedLenderStops() throws Exception {
        Directory.Worker w = worker("Worker One", 5);
        Facility f = agreement("5000.00");
        funding.setPaused(f.lenderId(), f.id(), true);
        assertThat(codeOf(() -> take(w, "100.00", f.id()))).isEqualTo("early_pay_paused");
        funding.setPaused(f.lenderId(), f.id(), false);
        take(w, "100.00", f.id());
        funding.setStatus(f.lenderId(), "SUSPENDED");
        assertThat(codeOf(() -> take(w, "100.00", f.id()))).isEqualTo("early_pay_paused");
    }

    @Test
    // Nobody can touch another company's or lender's agreements
    void agreementsBelongToTheirOwners() throws Exception {
        worker("Worker One", 5);
        Facility f = agreement("5000.00");
        UUID stranger = directory.createEmployer("Other " + UUID.randomUUID(), new BigDecimal("0.5"), BigDecimal.ZERO,
                new BigDecimal("50")).value().id();
        UUID otherLender = verifiedLender().value().id();
        goTo("2026-12-01");
        assertThat(codeOf(() -> repayments.repay(stranger, f.id(), NOVEMBER))).isEqualTo("not_found");
        assertThat(codeOf(() -> funding.accept(stranger, f.id()))).isEqualTo("not_found");
        assertThatThrownBy(() -> funding.end(stranger)).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> funding.setPaused(otherLender, f.id(), true)).isInstanceOf(ApiException.class);
        assertThat(funding.statementsForLender(otherLender)).isEmpty();
        // An employer that isn't looking can't be offered anything
        assertThat(codeOf(() -> funding.offer(otherLender, stranger, new BigDecimal("5000"), BigDecimal.ZERO, 5))).isEqualTo("not_found");
    }

    @Test
    // Accepting one offer turns the others down; a month with one or two people's pay isn't shown to lenders
    void offersAndWhatLendersSee() {
        worker("Worker One", 2);
        worker("Worker Two", 2);
        goTo("2026-12-01");
        payroll.lock(employerId, NOVEMBER);
        payroll.approve(employerId, NOVEMBER);
        funding.setSeeking(employerId, true);
        UUID a = verifiedLender().value().id(), b = verifiedLender().value().id();
        var seen = funding.applicants(a).stream().filter(x -> x.employerId().equals(employerId)).findFirst().orElseThrow();
        assertThat(seen.workers()).isEqualTo(2);
        assertThat(seen.payroll()).isEmpty();

        Facility first = funding.offer(a, employerId, new BigDecimal("5000"), new BigDecimal("8"), 5);
        Facility second = funding.offer(b, employerId, new BigDecimal("6000"), new BigDecimal("9"), 5);
        // One open offer per lender
        assertThatThrownBy(() -> funding.offer(a, employerId, new BigDecimal("9000"), BigDecimal.ZERO, 5))
                .hasMessageContaining("already have an offer");
        funding.accept(employerId, first.id());
        assertThat(funding.facility(second.id()).status()).isEqualTo("DECLINED");
    }

    @Test
    // The bank's webhook finds a repayment by its reference, and only with a valid signature
    void theBankConfirmsARepaymentOnTheWebhook() throws Exception {
        Directory.Worker w = worker("Worker One", 5);
        Facility f = agreement("5000.00");
        takeAndSettle(w, "300.00", f.id());
        goTo("2026-12-01");
        repayments.repay(employerId, f.id(), NOVEMBER);
        String ref = jdbc.queryForObject("select provider_ref from repayment where facility_id = ?", String.class, f.id());
        String body = "{\"providerRef\":\"" + ref + "\",\"status\":\"SETTLED\"}";
        mvc.perform(post("/webhooks/payouts").content(body).header("X-Mvuzo-Signature", "wrong")).andExpect(status().isUnauthorized());
        assertThat(statement(f).owed()).isEqualByComparingTo("308.00");
        mvc.perform(post("/webhooks/payouts").content(body)
                        .header("X-Mvuzo-Signature", WebhookSignature.sign("test-secret", body)))
                .andExpect(status().isOk()).andExpect(content().json("{\"result\":\"applied\"}"));
        assertThat(statement(f).owed()).isEqualByComparingTo("0");
    }
}
