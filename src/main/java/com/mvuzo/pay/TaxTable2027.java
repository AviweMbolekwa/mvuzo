package com.mvuzo.pay;

import com.mvuzo.common.Money;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.Period;
import java.util.List;

/**
 * SARS income tax for individuals, 2027 tax year (1 March 2026 - 28 February 2027).
 * Source: https://www.sars.gov.za/tax-rates/income-tax/rates-of-tax-for-individuals/
 */
public final class TaxTable2027 {
    // The last day of the tax year
    public static final LocalDate YEAR_END = LocalDate.of(2027, 2, 28);

    // Rebates: amounts taken off the tax. Everyone gets the primary one; older people get more.
    public static final BigDecimal PRIMARY_REBATE = new BigDecimal("17820");
    public static final BigDecimal SECONDARY_REBATE = new BigDecimal("9765"); // 65 and older
    public static final BigDecimal TERTIARY_REBATE = new BigDecimal("3249");  // 75 and older

    // One row of the SARS table: income above "above" pays "base" plus "rate" on the part above it
    private record Bracket(long above, long base, BigDecimal rate) {}

    // The SARS table, lowest income first
    private static final List<Bracket> BRACKETS = List.of(
            new Bracket(0, 0, new BigDecimal("0.18")),
            new Bracket(245_100, 44_118, new BigDecimal("0.26")),
            new Bracket(383_100, 79_998, new BigDecimal("0.31")),
            new Bracket(530_200, 125_599, new BigDecimal("0.36")),
            new Bracket(695_800, 185_215, new BigDecimal("0.39")),
            new Bracket(887_000, 259_783, new BigDecimal("0.41")),
            new Bracket(1_878_600, 666_339, new BigDecimal("0.45")));

    // Nobody needs to create a TaxTable2027 object; we only use its static methods
    private TaxTable2027() {}

    /** Tax payable on a year's taxable income, after age rebates. Never negative. */
    public static BigDecimal annualTax(BigDecimal taxableIncome, int ageAtYearEnd) {
        // No income, no tax
        if (taxableIncome.signum() <= 0) {
            return Money.ZERO;
        }
        // Find the highest bracket the income reaches
        Bracket bracket = BRACKETS.get(0);
        for (Bracket b : BRACKETS) {
            if (taxableIncome.compareTo(BigDecimal.valueOf(b.above())) > 0) {
                bracket = b;
            }
        }
        // Tax = the bracket's base amount + its rate on the income above the bracket's start
        BigDecimal tax = BigDecimal.valueOf(bracket.base())
                .add(taxableIncome.subtract(BigDecimal.valueOf(bracket.above())).multiply(bracket.rate()));
        // Add up the rebates this person gets, based on their age
        BigDecimal rebate = PRIMARY_REBATE;
        if (ageAtYearEnd >= 65) rebate = rebate.add(SECONDARY_REBATE);
        if (ageAtYearEnd >= 75) rebate = rebate.add(TERTIARY_REBATE);
        // Take the rebates off; if that goes below zero, the person pays nothing
        return Money.round(tax.subtract(rebate).max(BigDecimal.ZERO));
    }

    /** SARS applies age rebates by the person's age on the last day of the tax year. */
    public static int ageAtYearEnd(LocalDate dateOfBirth) {
        return Period.between(dateOfBirth, YEAR_END).getYears();
    }
}
