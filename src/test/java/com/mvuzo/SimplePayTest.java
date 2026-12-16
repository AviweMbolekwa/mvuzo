package com.mvuzo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.mvuzo.employer.Directory;
import com.mvuzo.ledger.Ledger;
import com.mvuzo.payroll.PayrollService;
import com.mvuzo.payroll.PayslipService;
import com.mvuzo.payout.PayoutService;
import com.mvuzo.simplepay.SimplePayProperties;
import com.mvuzo.simplepay.SimplePayService;
import com.mvuzo.simplepay.SimplePayService.Row;
import com.mvuzo.work.ClockService;
import com.mvuzo.work.ClockService.ClockRequest;
import java.io.IOException;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

// Starts the whole app with its own throwaway database and a pretend SimplePay
@SpringBootTest(properties = {
        "mvuzo.embedded-db.enabled=true",
        "mvuzo.embedded-db.persistent=false",
        "mvuzo.seed-demo=false",
        "mvuzo.fake-provider.auto-settle=false",
        "mvuzo.storage-dir=target/test-selfies",
        "mvuzo.webhook-secret=test-secret",
        "mvuzo.simplepay.api-key=" + FakeSimplePay.KEY
})
@AutoConfigureMockMvc
class SimplePayTest {

    /** Saturday 14 Nov 2026, 07:00 in South Africa */
    static final Instant SATURDAY = Instant.parse("2026-11-14T05:00:00Z");
    static final YearMonth NOVEMBER = YearMonth.of(2026, 11);
    static final double LAT = -33.9022, LNG = 18.6290;
    static final FakeSimplePay simplePay = start();

    static FakeSimplePay start() {
        try { return new FakeSimplePay(); } catch (IOException e) { throw new IllegalStateException(e); }
    }

    // Point the app at the pretend SimplePay instead of the real one
    @DynamicPropertySource
    static void address(DynamicPropertyRegistry registry) {
        registry.add("mvuzo.simplepay.base-url", simplePay::url);
    }

    @TestConfiguration
    static class Clocks {
        @Bean
        @Primary
        MutableClock testClock() { return new MutableClock(SATURDAY); }
    }

    @Autowired MutableClock clock;
    @Autowired Directory directory;
    @Autowired ClockService clockService;
    @Autowired PayoutService payouts;
    @Autowired PayrollService payroll;
    @Autowired PayslipService payslips;
    @Autowired Ledger ledger;
    @Autowired SimplePayService service;
    @Autowired SimplePayProperties props;
    @Autowired JdbcTemplate jdbc;
    @Autowired MockMvc mvc;

    final Random random = new Random();
    UUID employerId;
    String employerKey;
    Directory.Site site;
    Directory.Worker thandi, sipho;

    // Two workers at Mvuzo, and the same two people plus a weekly-paid one at SimplePay
    @BeforeEach
    void setUp() {
        clock.set(SATURDAY);
        simplePay.clear();
        jdbc.update("delete from simplepay_connection");
        var made = directory.createEmployer("SimplePay Co " + UUID.randomUUID(), new BigDecimal("0.5000"),
                new BigDecimal("10.00"), new BigDecimal("50.00"));
        employerId = made.value().id();
        employerKey = made.secret();
        site = directory.createSite(employerId, "Yard", LAT, LNG, 150);
        thandi = worker("Thandi Nkosi");
        sipho = worker("Sipho Dube");
        simplePay.employee(1, "Thandi", "Nkosi", 1, "2026-11-30");
        simplePay.employee(2, "Sipho", "Dube", 1, "2026-11-30");
        simplePay.employee(3, "Vernon", "Kok", 2, "2026-11-25");
    }

    Directory.Worker worker(String name) {
        return directory.createWorker(employerId, name, "Bricklayer", new BigDecimal("40.00"), new BigDecimal("160"),
                LocalDate.of(1990, 4, 1), "Capitec", "1234").value();
    }

    // A shift of some hours, starting at a given time
    void shift(Directory.Worker w, Instant from, int hours) {
        clockService.clockIn(w.id(), onSite(), from);
        clockService.clockOut(w.id(), onSite(), from.plus(Duration.ofHours(hours)));
    }

    ClockRequest onSite() {
        byte[] b = new byte[1500];
        random.nextBytes(b);
        b[0] = (byte) 0xFF; b[1] = (byte) 0xD8; b[2] = (byte) 0xFF;
        return new ClockRequest(site.id(), LAT, LNG, 10.0, Base64.getEncoder().encodeToString(b));
    }

    // Connect, match both workers, and lock November with the shifts worked so far
    void connectAndLock() {
        service.connect(employerId, 77);
        service.match(employerId, Map.of(thandi.id(), 1L, sipho.id(), 2L));
        lock();
    }

    void lock() {
        clock.set(Instant.parse("2026-12-01T06:00:00Z"));
        payroll.lock(employerId, NOVEMBER);
    }

    Row row(List<Row> rows, Directory.Worker w) {
        return rows.stream().filter(r -> r.workerId().equals(w.id())).findFirst().orElseThrow();
    }

    @Test
    // Hours, Sunday hours, the rate and early pay all reach the right payslip, and SimplePay's figures come back
    void aLockedMonthGoesToSimplePayAndItsFiguresComeBack() {
        shift(thandi, SATURDAY, 9);
        shift(thandi, SATURDAY.plus(Duration.ofDays(1)), 5); // Sunday
        shift(sipho, SATURDAY, 8);
        // Thandi takes R100 early (R10 fee), and it arrives
        clock.set(SATURDAY.plus(Duration.ofDays(2)));
        settleAdvance(thandi, "100.00");
        connectAndLock();

        List<Row> sent = service.send(employerId, NOVEMBER);
        assertThat(sent).allMatch(r -> r.status().equals("SENT") && r.simplePay() == null);
        assertThat(simplePay.regular.get(1L)).containsEntry("calc.basic_salary.hourly_paid", "true")
                .containsEntry("calc.basic_salary.normal_rate_input", "40.00");
        assertThat(simplePay.onSlip.get(1001L)).containsEntry("calc.basic_salary.normal_hours_input", "9.0000")
                .containsEntry("calc.repayment_of_advance.amount", "110.00");
        // The Sunday goes in by its date. Sipho worked no Sunday, so nothing is sent for him.
        assertThat(simplePay.byDay.get(1001L).toString()).isEqualTo("{\"2026-11-15\":{\"hours\":\"5.0000\"}}");
        assertThat(simplePay.byDay).doesNotContainKey(1002L);
        // Sipho took nothing early, so nothing is added to his payslip for it
        assertThat(simplePay.onSlip.get(1002L)).doesNotContainKey("calc.repayment_of_advance.amount")
                .doesNotContainKey("calc.extra_pay.amount");

        List<Row> read = service.read(employerId, NOVEMBER);
        // 8 h at R40 less 1% UIF is the same on both sides
        assertThat(row(read, sipho).simplePay().netPay()).isEqualByComparingTo("316.80");
        assertThat(row(read, sipho).netDifference()).isEqualByComparingTo("0.00");
        // SimplePay pays Thandi's 5 Sunday hours double, which Mvuzo doesn't: R200 more, less 1% UIF
        assertThat(row(read, thandi).netDifference()).isEqualByComparingTo("198.00");
    }

    void settleAdvance(Directory.Worker w, String amount) {
        // Ask for the money, hand it to the pretend bank, and let the bank say it arrived
        var p = payouts.request(w.id(), new BigDecimal(amount), UUID.randomUUID().toString()).payout();
        payouts.applyProviderUpdate(payouts.dispatch(p.id()).providerRef(), "SETTLED", null);
    }

    @Test
    // Election day (4 November 2026, declared by the President) is sent as a public holiday, not as ordinary hours
    void publicHolidayHoursGoInByDate() {
        shift(sipho, Instant.parse("2026-11-04T05:00:00Z"), 6);
        shift(sipho, SATURDAY, 8);
        connectAndLock();
        service.send(employerId, NOVEMBER);
        assertThat(simplePay.onSlip.get(1002L)).containsEntry("calc.basic_salary.normal_hours_input", "8.0000");
        assertThat(simplePay.byDay.get(1002L).toString()).isEqualTo("{\"2026-11-04\":{\"normal_hours\":\"6.0000\"}}");

        // If SimplePay refuses those hours, the worker isn't shown as sent
        simplePay.refuseDays = true;
        jdbc.update("delete from simplepay_slip");
        assertThat(row(service.send(employerId, NOVEMBER), sipho).problem()).contains("public-holiday hours: Invalid attribute");
    }

    @Test
    // Pressing Send twice leaves the same amounts, not double
    void sendingTwiceReplacesTheAmounts() {
        shift(sipho, SATURDAY, 8);
        connectAndLock();
        service.send(employerId, NOVEMBER);
        service.read(employerId, NOVEMBER);
        // Sending again clears the figures read before, until they're read again
        assertThat(row(service.send(employerId, NOVEMBER), sipho).simplePay()).isNull();
        assertThat(row(service.read(employerId, NOVEMBER), sipho).simplePay().gross()).isEqualByComparingTo("320.00");
    }

    @Test
    // One person's problem is shown next to their name and doesn't stop the others
    void problemsAreShownPerWorker() {
        shift(thandi, SATURDAY, 9);
        shift(sipho, SATURDAY, 8);
        service.connect(employerId, 77);
        service.match(employerId, Map.of(sipho.id(), 2L));
        assertThatThrownBy(() -> service.send(employerId, NOVEMBER)).hasMessageContaining("Lock payroll");
        lock();
        List<Row> rows = service.send(employerId, NOVEMBER);
        assertThat(row(rows, thandi).problem()).contains("Not matched");
        assertThat(row(rows, sipho).status()).isEqualTo("SENT");

        // SimplePay turns down a field: its own reason is shown
        service.match(employerId, Map.of(sipho.id(), 2L, thandi.id(), 1L));
        simplePay.refuse = "calc.basic_salary.normal_hours_input";
        assertThat(row(service.send(employerId, NOVEMBER), thandi).problem()).contains("Not allowed here");
        simplePay.refuse = null;
        assertThat(row(service.send(employerId, NOVEMBER), thandi).status()).isEqualTo("SENT");
    }

    @Test
    // A payslip that's already finalised isn't touched, and one ending on another day isn't used
    void finalisedOrMissingPayslipsAreLeftAlone() {
        shift(thandi, SATURDAY, 9);
        shift(sipho, SATURDAY, 8);
        simplePay.finalised.put(1001L, true);
        simplePay.slipDates.put(1002L, "2026-11-25");
        connectAndLock();
        List<Row> rows = service.send(employerId, NOVEMBER);
        assertThat(row(rows, thandi).problem()).contains("already finalised");
        assertThat(row(rows, sipho).problem()).contains("no payslip ending 30 November 2026");
        assertThat(simplePay.onSlip).isEmpty();
        assertThat(simplePay.regular).isEmpty();
    }

    @Test
    // A payslip finalised after it was sent keeps its figures, even if Send is pressed again
    void finalisingAfterwardsKeepsTheFigures() {
        shift(sipho, SATURDAY, 8);
        connectAndLock();
        service.send(employerId, NOVEMBER);
        // SimplePay is still busy: no figures yet, and no wrong ones either
        simplePay.working = true;
        assertThat(row(service.read(employerId, NOVEMBER), sipho).simplePay()).isNull();
        simplePay.working = false;
        simplePay.finalised.put(1002L, true);
        assertThat(row(service.read(employerId, NOVEMBER), sipho).finalised()).isTrue();
        Row again = row(service.send(employerId, NOVEMBER), sipho);
        assertThat(again.status()).isEqualTo("SENT");
        assertThat(again.simplePay().netPay()).isEqualByComparingTo("316.80");
    }

    @Test
    // Names are only suggested when there's no doubt, and wrong matches are refused
    void matchingIsCareful() {
        worker("Vernon Kok"); // weekly at SimplePay, so never suggested
        service.connect(employerId, 77);
        var choices = service.employees(employerId);
        assertThat(choices).filteredOn(c -> c.suggestedFor() != null).extracting(SimplePayService.Choice::id).containsExactly(1L, 2L);
        worker("THANDI  nkosi"); // now two workers have that name
        assertThat(service.employees(employerId).get(0).suggestedFor()).isNull();

        assertThatThrownBy(() -> service.match(employerId, Map.of(thandi.id(), 1L, sipho.id(), 1L))).hasMessageContaining("same employee");
        assertThatThrownBy(() -> service.match(employerId, Map.of(thandi.id(), 3L))).hasMessageContaining("isn't paid monthly");
        assertThatThrownBy(() -> service.match(employerId, Map.of(thandi.id(), 99L))).hasMessageContaining("not found");
        var other = directory.createEmployer("Other " + UUID.randomUUID(), new BigDecimal("0.5"), BigDecimal.ZERO, new BigDecimal("50"));
        var theirs = directory.createWorker(other.value().id(), "Not Yours", "Painter", new BigDecimal("40"), new BigDecimal("160"),
                LocalDate.of(1990, 4, 1), "Capitec", "1234").value();
        assertThatThrownBy(() -> service.match(employerId, Map.of(theirs.id(), 1L))).hasMessageContaining("not found");
    }

    @Test
    // The server's key belongs to one employer: nobody else can see or use that SimplePay account
    void onlyOneEmployerCanUseTheKey() throws Exception {
        service.connect(employerId, 77);
        var other = directory.createEmployer("Other " + UUID.randomUUID(), new BigDecimal("0.5"), BigDecimal.ZERO, new BigDecimal("50"));
        UUID otherId = other.value().id();
        assertThat(service.status(otherId).available()).isFalse();
        assertThatThrownBy(() -> service.companies(otherId)).hasMessageContaining("already uses");
        assertThatThrownBy(() -> service.connect(otherId, 77)).hasMessageContaining("already uses");
        assertThatThrownBy(() -> service.employees(otherId)).hasMessageContaining("Connect SimplePay");
        // The web address needs an employer key, and never shows the SimplePay key
        mvc.perform(get("/api/employer/simplepay")).andExpect(status().isUnauthorized());
        String page = mvc.perform(get("/api/employer/simplepay").header("X-Api-Key", employerKey)).andExpect(status().isOk())
                .andExpect(jsonPath("$.connection.companyName").value("Demo Company")).andReturn().getResponse().getContentAsString();
        assertThat(page).doesNotContain(FakeSimplePay.KEY);
        assertThat(props.toString()).doesNotContain(FakeSimplePay.KEY);
    }

    @Test
    // Payday: every payslip must be final first, and then SimplePay's amounts are paid, booked and printed
    void approvingPaysSimplePaysFigures() {
        shift(thandi, SATURDAY, 9);
        shift(thandi, SATURDAY.plus(Duration.ofDays(1)), 5); // Sunday
        shift(sipho, SATURDAY, 8);
        clock.set(SATURDAY.plus(Duration.ofDays(2)));
        settleAdvance(thandi, "100.00");
        simplePay.medicalAid = 50;
        simplePay.pension = 30;
        connectAndLock();

        // Not sent, then sent but still open: refused each time, and nothing is paid
        assertThatThrownBy(() -> service.approve(employerId, NOVEMBER)).hasMessageContaining("Send the month to SimplePay");
        service.send(employerId, NOVEMBER);
        simplePay.finalised.put(1001L, true);
        assertThatThrownBy(() -> service.approve(employerId, NOVEMBER)).hasMessageContaining("Finalise in SimplePay").hasMessageContaining("Sipho Dube");
        // Going around the button doesn't help: payroll itself refuses
        assertThatThrownBy(() -> payroll.approve(employerId, NOVEMBER)).hasMessageContaining("Finalise in SimplePay");
        assertThat(ledger.balance(Ledger.employerBank(employerId))).isEqualByComparingTo("-100.00"); // only the early pay

        simplePay.finalised.put(1002L, true);
        var run = service.approve(employerId, NOVEMBER);
        assertThat(run.settledBy()).isEqualTo("SIMPLEPAY");
        // Thandi: 9 h at R40 + 5 Sunday hours at R80 = R760, less 1% UIF, R110 early pay and R50 medical aid
        var line = run.lines().stream().filter(l -> l.workerId().equals(thandi.id())).findFirst().orElseThrow();
        assertThat(line.gross()).isEqualByComparingTo("760.00");
        assertThat(line.otherDeductions()).isEqualByComparingTo("50.00");
        assertThat(line.netDue()).isEqualByComparingTo("592.40");
        assertThat(payroll.bankFile(employerId, NOVEMBER)).contains(",592.40,").contains(",266.80,");

        // The ledger agrees: nobody is owed anything more, and what left the bank is what was paid
        assertThat(ledger.grandTotal()).isEqualByComparingTo("0");
        assertThat(ledger.balance(Ledger.wagesPayable(thandi.id()))).isEqualByComparingTo("0");
        assertThat(ledger.balance(Ledger.wagesPayable(sipho.id()))).isEqualByComparingTo("0");
        assertThat(ledger.balance(Ledger.employerBank(employerId))).isEqualByComparingTo("-959.20"); // 100 + 592.40 + 266.80
        assertThat(ledger.balance(Ledger.wagesExpense(employerId))).isEqualByComparingTo("1080.00"); // 760 + 320
        // Medical aid 2 x R50 and pension 2 x R30 still have to be paid over
        assertThat(ledger.balance(Ledger.deductionsPayable(employerId))).isEqualByComparingTo("-160.00");
        // SARS gets what SimplePay says: UIF from both sides, and the skills levy
        assertThat(run.sars().uif()).isEqualByComparingTo("21.60");
        assertThat(run.sars().sdl()).isEqualByComparingTo("10.80");
        assertThat(ledger.balance(Ledger.uifPayable(employerId))).isEqualByComparingTo("-21.60");
        assertThat(ledger.balance(Ledger.sdlPayable(employerId))).isEqualByComparingTo("-10.80");

        // The payslip adds up to the same pay
        var slip = payslips.forWorker(thandi.id(), NOVEMBER);
        assertThat(slip.earnings().stream().map(PayslipService.Line::amount).reduce(BigDecimal.ZERO, BigDecimal::add)).isEqualByComparingTo("760.00");
        assertThat(slip.netPay()).isEqualByComparingTo("692.40");
        assertThat(slip.totalPaid()).isEqualByComparingTo("692.40");
        assertThat(slip.paidOnPayday()).isEqualByComparingTo("592.40");
        assertThat(slip.notes().toString()).contains("SimplePay's payslip is the official one");

        // Our own figures are kept for comparison, and a paid month can't be sent or paid again
        assertThat(row(service.month(employerId, NOVEMBER), thandi).mvuzo().gross()).isEqualByComparingTo("560.00");
        assertThatThrownBy(() -> service.send(employerId, NOVEMBER)).hasMessageContaining("already approved");
        assertThatThrownBy(() -> service.approve(employerId, NOVEMBER)).hasMessageContaining("already approved");
    }

    @Test
    // Early pay that's missing from SimplePay's payslip, or a payslip that was reopened, stops payday
    void aWrongOrReopenedPayslipIsNotPaid() {
        shift(thandi, SATURDAY, 9);
        clock.set(SATURDAY.plus(Duration.ofDays(2)));
        settleAdvance(thandi, "100.00");
        connectAndLock();
        service.send(employerId, NOVEMBER);
        // Someone removes the early pay in SimplePay: paying that would give Thandi R110 twice
        String early = simplePay.onSlip.get(1001L).remove("calc.repayment_of_advance.amount");
        simplePay.finalised.put(1001L, true);
        assertThatThrownBy(() -> service.approve(employerId, NOVEMBER)).hasMessageContaining("wrong amount for early pay");
        simplePay.onSlip.get(1001L).put("calc.repayment_of_advance.amount", early);

        // Final when last read, then reopened: approving looks again and notices
        assertThat(row(service.read(employerId, NOVEMBER), thandi).finalised()).isTrue();
        assertThat(payroll.get(employerId, NOVEMBER).waiting()).isEmpty();
        simplePay.finalised.put(1001L, false);
        assertThatThrownBy(() -> service.approve(employerId, NOVEMBER)).hasMessageContaining("Finalise in SimplePay");
        // SimplePay unreachable: no payday on old figures
        simplePay.finalised.put(1001L, true);
        simplePay.status = 503;
        assertThatThrownBy(() -> service.approve(employerId, NOVEMBER)).hasMessageContaining("down for maintenance");
        simplePay.status = 200;
        assertThat(service.approve(employerId, NOVEMBER).status()).isEqualTo("APPROVED");
        assertThat(ledger.balance(Ledger.wagesPayable(thandi.id()))).isEqualByComparingTo("0");
    }

    @Test
    // An employer without SimplePay is paid on Mvuzo's figures, as before
    void withoutSimplePayNothingChanges() {
        shift(sipho, SATURDAY, 8);
        lock();
        var run = service.approve(employerId, NOVEMBER);
        assertThat(run.settledBy()).isEqualTo("MVUZO");
        assertThat(run.totals().netDue()).isEqualByComparingTo("316.80");
        assertThat(simplePay.requests).isZero();
    }

    @Test
    // SimplePay being down or refusing the key gives a plain message, and the page itself still works
    void simplePayBeingDownIsExplained() {
        shift(sipho, SATURDAY, 8);
        connectAndLock();
        simplePay.status = 503;
        assertThatThrownBy(() -> service.send(employerId, NOVEMBER)).hasMessageContaining("down for maintenance");
        simplePay.status = 429;
        assertThatThrownBy(() -> service.send(employerId, NOVEMBER)).hasMessageContaining("hourly limit");
        // Showing the month uses no requests, so the page can refresh itself freely
        int before = simplePay.requests;
        assertThat(row(service.month(employerId, NOVEMBER), sipho).status()).isEqualTo("NOT_SENT");
        service.status(employerId);
        assertThat(simplePay.requests).isEqualTo(before);
    }
}
