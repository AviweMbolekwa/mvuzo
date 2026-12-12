package com.mvuzo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.mvuzo.employer.Directory;
import com.mvuzo.ledger.Ledger;
import com.mvuzo.payout.PayoutService;
import com.mvuzo.payroll.PayrollService;
import com.mvuzo.payroll.PayslipService;
import com.mvuzo.work.ClockService;
import com.mvuzo.work.ClockService.ClockRequest;
import com.mvuzo.work.CorrectionService;
import com.mvuzo.work.OpenShiftService;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.Base64;
import java.util.Random;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

@SpringBootTest(properties = {
        "mvuzo.embedded-db.enabled=true",
        "mvuzo.embedded-db.persistent=false",
        "mvuzo.seed-demo=false",
        "mvuzo.fake-provider.auto-settle=false",
        "mvuzo.storage-dir=target/test-selfies",
        "mvuzo.webhook-secret=test-secret"
})
class PayslipAndTimeFixTest {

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
    @Autowired CorrectionService corrections;
    @Autowired OpenShiftService openShifts;
    @Autowired PayoutService payouts;
    @Autowired PayrollService payroll;
    @Autowired PayslipService payslips;
    @Autowired Ledger ledger;

    final Random random = new Random();
    UUID employerId;
    Directory.Site site;

    @BeforeEach
    void employer() {
        clock.set(MORNING);
        employerId = directory.createEmployer("Payslip Co " + UUID.randomUUID(), new BigDecimal("0.5000"),
                new BigDecimal("10.00"), new BigDecimal("50.00")).value().id();
        directory.updateAddress(employerId, "1 Test Street, Bellville, 7530");
        site = directory.createSite(employerId, "Yard", LAT, LNG, 150);
    }

    @AfterEach
    void ledgerStillBalances() {
        assertThat(ledger.grandTotal()).isEqualByComparingTo("0");
    }

    Directory.Worker worker() {
        return directory.createWorker(employerId, "Worker " + random.nextInt(100000), "Bricklayer",
                new BigDecimal("40.00"), new BigDecimal("160"), LocalDate.of(1990, 4, 1), "Capitec", "1234").value();
    }

    ClockRequest onSite() {
        byte[] b = new byte[1500];
        random.nextBytes(b);
        b[0] = (byte) 0xFF; b[1] = (byte) 0xD8; b[2] = (byte) 0xFF;
        return new ClockRequest(site.id(), LAT, LNG, 10.0, Base64.getEncoder().encodeToString(b));
    }

    @Test
    void aForgottenClockOutIsPaidOnceTheManagerApproves() {
        Directory.Worker w = worker();
        clockService.clockIn(w.id(), onSite(), MORNING);
        clock.set(MORNING.plus(Duration.ofHours(13))); // home by now, still "on shift"

        assertThatThrownBy(() -> corrections.forgotClockOut(w.id(), MORNING.plus(Duration.ofHours(14)), "Left at 4"))
                .hasMessageContaining("hasn't happened yet");
        var fix = corrections.forgotClockOut(w.id(), MORNING.plus(Duration.ofHours(9)), "Phone died at 4pm");
        assertThat(fix.status()).isEqualTo("PENDING");
        assertThat(fix.minutes()).isEqualTo(540);
        assertThatThrownBy(() -> corrections.forgotClockOut(w.id(), MORNING.plus(Duration.ofHours(9)), "again"))
                .hasMessageContaining("already asked");
        assertThat(payouts.balance(w.id()).earnedNet()).isEqualByComparingTo("0.00"); // nothing until approved

        var approved = corrections.approve(employerId, fix.id(), null);
        assertThat(approved.status()).isEqualTo("APPROVED");
        assertThat(payouts.balance(w.id()).earnedNet()).isEqualByComparingTo("356.40");
        assertThatThrownBy(() -> corrections.approve(employerId, fix.id(), null)).hasMessageContaining("already approved");

        // They can clock in again the next day
        assertThat(clockService.clockIn(w.id(), onSite(), MORNING.plus(Duration.ofHours(24))).accepted()).isTrue();
        clockService.clockOut(w.id(), onSite(), MORNING.plus(Duration.ofHours(25)));
    }

    @Test
    void clockingOutInTheAppCancelsTheRequest() {
        Directory.Worker w = worker();
        clockService.clockIn(w.id(), onSite(), MORNING);
        clock.set(MORNING.plus(Duration.ofHours(9)));
        var fix = corrections.forgotClockOut(w.id(), MORNING.plus(Duration.ofHours(8)), "Thought I forgot");
        clockService.clockOut(w.id(), onSite(), MORNING.plus(Duration.ofHours(9)));
        assertThat(corrections.find(fix.id()).status()).isEqualTo("CANCELLED");
        assertThatThrownBy(() -> corrections.approve(employerId, fix.id(), null)).hasMessageContaining("already cancelled");
        assertThat(payouts.balance(w.id()).earnedNet()).isEqualByComparingTo("356.40"); // paid once, not twice
    }

    @Test
    void aMissedShiftNeedsApprovalAndCantOverlapRecordedTime() {
        Directory.Worker w = worker();
        Instant yesterday = MORNING.minus(Duration.ofDays(1));
        var fix = corrections.missedShift(w.id(), site.id(), yesterday, yesterday.plus(Duration.ofHours(9)), "No signal at the yard");
        assertThatThrownBy(() -> corrections.missedShift(w.id(), site.id(), yesterday.plus(Duration.ofHours(2)),
                yesterday.plus(Duration.ofHours(4)), "dup")).hasMessageContaining("already asked");
        assertThatThrownBy(() -> corrections.missedShift(w.id(), site.id(), yesterday, yesterday.plus(Duration.ofHours(17)), "long"))
                .hasMessageContaining("16 hours");
        assertThatThrownBy(() -> corrections.missedShift(w.id(), site.id(), MORNING.minus(Duration.ofDays(40)),
                MORNING.minus(Duration.ofDays(40)).plus(Duration.ofHours(8)), "old")).hasMessageContaining("31 days");
        assertThatThrownBy(() -> corrections.reject(employerId, fix.id(), " ")).hasMessageContaining("why");

        corrections.approve(employerId, fix.id(), "Checked with the foreman");
        assertThat(payouts.balance(w.id()).earnedNet()).isEqualByComparingTo("356.40");
        assertThatThrownBy(() -> corrections.missedShift(w.id(), site.id(), yesterday.plus(Duration.ofHours(8)),
                yesterday.plus(Duration.ofHours(10)), "overlap")).hasMessageContaining("overlaps");

        var other = corrections.missedShift(w.id(), site.id(), yesterday.minus(Duration.ofDays(1)),
                yesterday.minus(Duration.ofDays(1)).plus(Duration.ofHours(8)), "Also that day");
        var rejected = corrections.reject(employerId, other.id(), "You were on leave that day");
        assertThat(rejected.status()).isEqualTo("REJECTED");
        assertThat(corrections.forWorker(w.id())).extracting(CorrectionService.Correction::status)
                .containsExactly("REJECTED", "APPROVED");
    }

    @Test
    void aWaitingFixStopsPayrollFromLocking() {
        Directory.Worker w = worker();
        Instant monday = MORNING.minus(Duration.ofDays(1));
        var fix = corrections.missedShift(w.id(), site.id(), monday, monday.plus(Duration.ofHours(8)), "Forgot my phone");
        clock.set(Instant.parse("2026-12-01T08:00:00Z"));
        assertThat(payroll.get(employerId, YearMonth.of(2026, 11)).blockers()).anyMatch(b -> b.contains("time fix"));

        corrections.approve(employerId, fix.id(), null);
        payroll.lock(employerId, YearMonth.of(2026, 11));
        Instant later = monday.plus(Duration.ofDays(1));
        assertThatThrownBy(() -> corrections.missedShift(w.id(), site.id(), later, later.plus(Duration.ofHours(8)), "late"))
                .hasMessageContaining("already closed");
    }

    @Test
    void thePayslipAddsUp() {
        Directory.Worker w = worker();
        clockService.clockIn(w.id(), onSite(), MORNING.minus(Duration.ofDays(1)));
        clockService.clockOut(w.id(), onSite(), MORNING.minus(Duration.ofDays(1)).plus(Duration.ofHours(9)));
        var shift = openShifts.post(employerId, site.id(), MORNING.plus(Duration.ofMinutes(10)),
                MORNING.plus(Duration.ofHours(9)), new BigDecimal("150.00"), null).shift();
        openShifts.claim(w.id(), shift.id());
        clockService.clockIn(w.id(), onSite(), MORNING);
        var out = clockService.clockOut(w.id(), onSite(), MORNING.plus(Duration.ofHours(9)));
        settle(out.instantPayoutId());
        clock.set(MORNING.plus(Duration.ofHours(10)));
        var advance = payouts.request(w.id(), new BigDecimal("100.00"), "adv-1").payout();
        payouts.dispatch(advance.id());
        settle(advance.id());

        // Only a closed month has a payslip
        assertThatThrownBy(() -> payslips.forWorker(w.id(), YearMonth.of(2026, 11))).hasMessageContaining("Payslip");
        clock.set(Instant.parse("2026-12-01T08:00:00Z"));
        payroll.lock(employerId, YearMonth.of(2026, 11));

        var slip = payslips.forWorker(w.id(), YearMonth.of(2026, 11));
        assertThat(slip.employerAddress()).isEqualTo("1 Test Street, Bellville, 7530");
        assertThat(slip.occupation()).isEqualTo("Bricklayer");
        assertThat(slip.hoursWorked()).isEqualByComparingTo("18.0");
        assertThat(slip.earnings()).extracting(PayslipService.Line::label)
                .containsExactly("Hours worked", "Open shifts", "Open-shift bonuses");
        BigDecimal earned = slip.earnings().stream().map(PayslipService.Line::amount).reduce(BigDecimal.ZERO, BigDecimal::add);
        assertThat(earned).isEqualByComparingTo(slip.gross()).isEqualByComparingTo("870.00"); // 360 + 360 + 150
        assertThat(slip.deductions()).extracting(PayslipService.Line::label)
                .containsExactly("Income tax (PAYE)", "UIF", "Early-pay fees");
        assertThat(slip.netPay()).isEqualByComparingTo(slip.gross().subtract(slip.totalDeductions()));
        assertThat(slip.paidBeforePayday()).hasSize(2);
        assertThat(slip.paidBeforePaydayTotal()).isEqualByComparingTo("604.90"); // 504.90 open shift + 100 early pay
        assertThat(slip.netPay().subtract(slip.paidBeforePaydayTotal())).isEqualByComparingTo(slip.paidOnPayday());
        assertThat(slip.totalPaid()).isEqualByComparingTo(slip.netPay());
        assertThat(slip.yearToDate().taxYear()).isEqualTo("March 2026 to February 2027");
        assertThat(slip.yearToDate().gross()).isEqualByComparingTo("870.00");
        assertThat(payslips.list(w.id())).extracting(PayslipService.Summary::period).containsExactly("2026-11");

        // Another employer can't open it
        UUID otherEmployer = directory.createEmployer("Other " + UUID.randomUUID(), new BigDecimal("0.5"),
                BigDecimal.ZERO, new BigDecimal("50")).value().id();
        assertThatThrownBy(() -> payslips.forEmployer(otherEmployer, w.id(), YearMonth.of(2026, 11)))
                .hasMessageContaining("not found");
    }

    void settle(UUID payoutId) {
        payouts.applyProviderUpdate(payouts.find(payoutId).providerRef(), "SETTLED", null);
    }
}
