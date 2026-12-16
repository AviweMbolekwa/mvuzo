package com.mvuzo;

import static org.assertj.core.api.Assertions.assertThat;

import com.mvuzo.config.MvuzoProperties;
import com.mvuzo.pay.PayCalculator;
import com.mvuzo.pay.TaxTable2027;
import com.mvuzo.work.Geo;
import java.math.BigDecimal;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;

// Fast checks of the tax and pay sums. No database or app needed.
class TaxAndPayTest {

    // A pay calculator with UIF at 1% on pay up to R17 712 a month
    @Test
    // Public holidays, checked against the dates on gov.za and the calendar for Easter
    void publicHolidaysFollowTheAct() {
        var y2026 = com.mvuzo.pay.PublicHolidays.of(2026, java.util.List.of(LocalDate.of(2026, 11, 4), LocalDate.of(2029, 1, 2)));
        // Good Friday, Family Day, the Monday after Women's Day (a Sunday in 2026), and the declared election day
        assertThat(y2026).contains(LocalDate.of(2026, 4, 3), LocalDate.of(2026, 4, 6), LocalDate.of(2026, 8, 10), LocalDate.of(2026, 11, 4));
        // 12 ordinary ones + the Monday + the election day; a day declared for another year is left out
        assertThat(y2026).hasSize(14);
        // Easter 2027 is 28 March, and Human Rights Day falls on a Sunday that year
        assertThat(com.mvuzo.pay.PublicHolidays.of(2027, java.util.List.of())).contains(LocalDate.of(2027, 3, 26), LocalDate.of(2027, 3, 29), LocalDate.of(2027, 3, 22));
    }

    private final PayCalculator calc = new PayCalculator(new MvuzoProperties(false, true, "data/test", "s", "http://x",
            null, null, new MvuzoProperties.Uif(new BigDecimal("0.01"), new BigDecimal("17712.00")), null, false, ""));

    // A short way to write an exact rand amount: r("120.00")
    private static BigDecimal r(String v) { return new BigDecimal(v); }

    @Test
    // Below the tax threshold (R99 000 a year for under-65s), the tax is 0
    void nobodyUnderTheThresholdPaysTax() {
        assertThat(TaxTable2027.annualTax(r("99000"), 30)).isEqualByComparingTo("0");
        assertThat(TaxTable2027.annualTax(r("98999"), 30)).isEqualByComparingTo("0");
    }

    @Test
    // Compare our tax with the fixed amounts in SARS's published tax table
    void matchesSarsBracketBaseAmounts() {
        // At each bracket's upper edge, tax before rebates equals the next bracket's base amount
        assertThat(TaxTable2027.annualTax(r("245100"), 30)).isEqualByComparingTo("26298.00");   // 44 118 - 17 820
        assertThat(TaxTable2027.annualTax(r("383100"), 30)).isEqualByComparingTo("62178.00");   // 79 998 - 17 820
        assertThat(TaxTable2027.annualTax(r("887000"), 30)).isEqualByComparingTo("241963.00");  // 259 783 - 17 820
        assertThat(TaxTable2027.annualTax(r("2000000"), 30))
                .isEqualByComparingTo("703149.00"); // 666 339 + 45% of 121 400 - 17 820
    }

    @Test
    // People 65 and older get an extra rebate, and 75 and older a third one, so they pay less tax
    void olderPeopleGetTheExtraRebates() {
        BigDecimal income = r("200000"); // 36 000 before rebates
        assertThat(TaxTable2027.annualTax(income, 64)).isEqualByComparingTo("18180.00");
        assertThat(TaxTable2027.annualTax(income, 65)).isEqualByComparingTo("8415.00");
        assertThat(TaxTable2027.annualTax(income, 75)).isEqualByComparingTo("5166.00");
        // Age counts on the last day of the tax year (end of February 2027): turning 65 on 28 Feb counts, on 1 March doesn't
        assertThat(TaxTable2027.ageAtYearEnd(LocalDate.of(1962, 2, 28))).isEqualTo(65);
        assertThat(TaxTable2027.ageAtYearEnd(LocalDate.of(1962, 3, 1))).isEqualTo(64);
    }

    @Test
    // R120 an hour x 160 hours x 12 months = R230 400 a year. The tax on that is R23 652,
    // so about 10.27% of every shift is held back for tax.
    void shiftPayWithholdsPayeAtTheEffectiveRate() {
        BigDecimal rate = calc.effectivePayeRate(r("120.00"), r("160"), LocalDate.of(1983, 7, 18));
        assertThat(rate).isEqualByComparingTo("0.102656"); // 23 652 / 230 400
        // A 9-hour shift (540 minutes): R1 080 gross, minus tax and 1% UIF
        PayCalculator.SessionPay p = calc.forSession(r("120.00"), 540, rate, BigDecimal.ZERO);
        assertThat(p.gross()).isEqualByComparingTo("1080.00");
        assertThat(p.paye()).isEqualByComparingTo("110.87");
        assertThat(p.uif()).isEqualByComparingTo("10.80");
        assertThat(p.net()).isEqualByComparingTo("958.33");
    }

    @Test
    // UIF is at most R177.12 a month (1% of R17 712)
    void uifStopsAtTheMonthlyCap() {
        assertThat(calc.uifMonthlyCap()).isEqualByComparingTo("177.12");
        // R170 already paid this month: only R7.12 more is taken
        PayCalculator.SessionPay p = calc.forSession(r("500.00"), 600, BigDecimal.ZERO, r("170.00"));
        assertThat(p.uif()).isEqualByComparingTo("7.12");
        // Already at the cap: nothing more is taken
        PayCalculator.SessionPay none = calc.forSession(r("500.00"), 600, BigDecimal.ZERO, r("177.12"));
        assertThat(none.uif()).isEqualByComparingTo("0.00");
    }

    @Test
    void geofenceDistance() {
        // One thousandth of a degree of latitude is about 111 m
        assertThat(Geo.distanceMeters(-33.9022, 18.6290, -33.9032, 18.6290)).isBetween(110.0, 112.0);
    }
}
