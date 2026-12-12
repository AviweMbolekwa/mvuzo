package com.mvuzo.pay;

import com.mvuzo.common.Money;
import com.mvuzo.config.MvuzoProperties;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import org.springframework.stereotype.Component;

/**
 * Turns verified minutes into gross pay, PAYE, UIF and net pay.
 *
 * <p>During the month PAYE is withheld at the worker's effective rate on their expected monthly
 * earnings, so early payouts never include money that belongs to SARS. At month end the payroll
 * run recalculates PAYE on actual earnings and posts the difference.
 */
// Words used here: gross = pay before deductions; PAYE = income tax; UIF = unemployment insurance;
// net = what's left for the worker (gross - PAYE - UIF)
@Component
public class PayCalculator {
    private static final BigDecimal TWELVE = BigDecimal.valueOf(12);
    private static final BigDecimal SIXTY = BigDecimal.valueOf(60);

    // The UIF rate (1%) and the most UIF that can be taken from one worker in a month
    private final BigDecimal uifRate;
    private final BigDecimal uifMonthlyCap;

    public PayCalculator(MvuzoProperties props) {
        // Read the rate from the settings
        this.uifRate = props.uif().rate();
        // The monthly cap = 1% of the UIF ceiling (R17 712), which is R177,12
        this.uifMonthlyCap = Money.round(props.uif().monthlyCeiling().multiply(uifRate));
    }

    // The result for one shift (or one bonus): gross, the two deductions, and net
    public record SessionPay(BigDecimal gross, BigDecimal paye, BigDecimal uif, BigDecimal net) {}

    public BigDecimal uifMonthlyCap() {
        return uifMonthlyCap;
    }

    // The share of each rand that goes to tax, for a worker earning their usual amount every month
    public BigDecimal effectivePayeRate(BigDecimal hourlyRate, BigDecimal expectedMonthlyHours, LocalDate dob) {
        // What the worker would earn in a full year: rate x hours a month x 12
        BigDecimal annual = hourlyRate.multiply(expectedMonthlyHours).multiply(TWELVE);
        // No pay expected: no tax
        if (annual.signum() <= 0) {
            return BigDecimal.ZERO;
        }
        // The yearly tax on that amount, from the SARS table
        BigDecimal tax = TaxTable2027.annualTax(annual, TaxTable2027.ageAtYearEnd(dob));
        // Tax divided by income gives the rate, such as 0.054321 (about 5.4%)
        return tax.divide(annual, 6, RoundingMode.HALF_UP);
    }

    /**
     * @param uifAlreadyThisMonth employee UIF already deducted in this pay period, for the monthly cap
     */
    public SessionPay forSession(BigDecimal hourlyRate, int minutes, BigDecimal effectivePayeRate,
                                 BigDecimal uifAlreadyThisMonth) {
        // Gross for the shift = hourly rate x minutes / 60, rounded to cents
        BigDecimal gross = hourlyRate.multiply(BigDecimal.valueOf(minutes)).divide(SIXTY, 2, RoundingMode.HALF_UP);
        // Then work out the deductions the same way as for any other amount
        return forGross(gross, effectivePayeRate, uifAlreadyThisMonth);
    }

    /** Pay on an amount that isn't clocked time, such as a bonus or milestone payment. */
    public SessionPay forGross(BigDecimal grossAmount, BigDecimal effectivePayeRate, BigDecimal uifAlreadyThisMonth) {
        // Gross, rounded to cents
        BigDecimal gross = Money.round(grossAmount);
        // Tax = gross x the worker's tax rate
        BigDecimal paye = Money.round(gross.multiply(effectivePayeRate));
        // How much more UIF may still be taken this month before the cap is reached
        BigDecimal uifRoom = uifMonthlyCap.subtract(uifAlreadyThisMonth).max(BigDecimal.ZERO);
        // UIF = 1% of gross, but never more than the room left
        BigDecimal uif = Money.round(gross.multiply(uifRate)).min(uifRoom);
        // Net = gross - tax - UIF
        BigDecimal net = gross.subtract(paye).subtract(uif);
        return new SessionPay(gross, paye, Money.round(uif), Money.round(net));
    }

    public BigDecimal uifRate() {
        return uifRate;
    }

    /** Final PAYE for a month, by annualising that month's actual gross. */
    public BigDecimal monthlyPaye(BigDecimal monthGross, LocalDate dob) {
        // Pretend every month is like this one: tax on (this month x 12)...
        BigDecimal annualTax = TaxTable2027.annualTax(monthGross.multiply(TWELVE), TaxTable2027.ageAtYearEnd(dob));
        // ...then take one twelfth of that tax for this month
        return annualTax.divide(TWELVE, 2, RoundingMode.HALF_UP);
    }
}
