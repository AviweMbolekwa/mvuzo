package com.mvuzo;

import static org.assertj.core.api.Assertions.assertThat;

import com.mvuzo.config.MvuzoProperties;
import com.mvuzo.pay.PayCalculator;
import com.mvuzo.pay.TaxTable2027;
import com.mvuzo.work.Geo;
import java.math.BigDecimal;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;

class TaxAndPayTest {

    private final PayCalculator calc = new PayCalculator(new MvuzoProperties(false, true, "data/test", "s", "http://x",
            null, null, new MvuzoProperties.Uif(new BigDecimal("0.01"), new BigDecimal("17712.00")), null));

    private static BigDecimal r(String v) { return new BigDecimal(v); }

    @Test
    void nobodyUnderTheThresholdPaysTax() {
        assertThat(TaxTable2027.annualTax(r("99000"), 30)).isEqualByComparingTo("0");
        assertThat(TaxTable2027.annualTax(r("98999"), 30)).isEqualByComparingTo("0");
    }

    @Test
    void matchesSarsBracketBaseAmounts() {
        // At each bracket's upper edge, tax before rebates equals the next bracket's base amount
        assertThat(TaxTable2027.annualTax(r("245100"), 30)).isEqualByComparingTo("26298.00");   // 44 118 - 17 820
        assertThat(TaxTable2027.annualTax(r("383100"), 30)).isEqualByComparingTo("62178.00");   // 79 998 - 17 820
        assertThat(TaxTable2027.annualTax(r("887000"), 30)).isEqualByComparingTo("241963.00");  // 259 783 - 17 820
        assertThat(TaxTable2027.annualTax(r("2000000"), 30))
                .isEqualByComparingTo("703149.00"); // 666 339 + 45% of 121 400 - 17 820
    }

    @Test
    void olderPeopleGetTheExtraRebates() {
        BigDecimal income = r("200000"); // 36 000 before rebates
        assertThat(TaxTable2027.annualTax(income, 64)).isEqualByComparingTo("18180.00");
        assertThat(TaxTable2027.annualTax(income, 65)).isEqualByComparingTo("8415.00");
        assertThat(TaxTable2027.annualTax(income, 75)).isEqualByComparingTo("5166.00");
        assertThat(TaxTable2027.ageAtYearEnd(LocalDate.of(1962, 2, 28))).isEqualTo(65);
        assertThat(TaxTable2027.ageAtYearEnd(LocalDate.of(1962, 3, 1))).isEqualTo(64);
    }

    @Test
    void shiftPayWithholdsPayeAtTheEffectiveRate() {
        BigDecimal rate = calc.effectivePayeRate(r("120.00"), r("160"), LocalDate.of(1983, 7, 18));
        assertThat(rate).isEqualByComparingTo("0.102656"); // 23 652 / 230 400
        PayCalculator.SessionPay p = calc.forSession(r("120.00"), 540, rate, BigDecimal.ZERO);
        assertThat(p.gross()).isEqualByComparingTo("1080.00");
        assertThat(p.paye()).isEqualByComparingTo("110.87");
        assertThat(p.uif()).isEqualByComparingTo("10.80");
        assertThat(p.net()).isEqualByComparingTo("958.33");
    }

    @Test
    void uifStopsAtTheMonthlyCap() {
        assertThat(calc.uifMonthlyCap()).isEqualByComparingTo("177.12");
        PayCalculator.SessionPay p = calc.forSession(r("500.00"), 600, BigDecimal.ZERO, r("170.00"));
        assertThat(p.uif()).isEqualByComparingTo("7.12");
        PayCalculator.SessionPay none = calc.forSession(r("500.00"), 600, BigDecimal.ZERO, r("177.12"));
        assertThat(none.uif()).isEqualByComparingTo("0.00");
    }

    @Test
    void geofenceDistance() {
        // One thousandth of a degree of latitude is about 111 m
        assertThat(Geo.distanceMeters(-33.9022, 18.6290, -33.9032, 18.6290)).isBetween(110.0, 112.0);
    }
}
