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
@Component
public class PayCalculator {
    private static final BigDecimal TWELVE = BigDecimal.valueOf(12);
    private static final BigDecimal SIXTY = BigDecimal.valueOf(60);

    private final BigDecimal uifRate;
    private final BigDecimal uifMonthlyCap;

    public PayCalculator(MvuzoProperties props) {
        this.uifRate = props.uif().rate();
        this.uifMonthlyCap = Money.round(props.uif().monthlyCeiling().multiply(uifRate));
    }

    public record SessionPay(BigDecimal gross, BigDecimal paye, BigDecimal uif, BigDecimal net) {}

    public BigDecimal uifMonthlyCap() {
        return uifMonthlyCap;
    }

    public BigDecimal effectivePayeRate(BigDecimal hourlyRate, BigDecimal expectedMonthlyHours, LocalDate dob) {
        BigDecimal annual = hourlyRate.multiply(expectedMonthlyHours).multiply(TWELVE);
        if (annual.signum() <= 0) {
            return BigDecimal.ZERO;
        }
        BigDecimal tax = TaxTable2027.annualTax(annual, TaxTable2027.ageAtYearEnd(dob));
        return tax.divide(annual, 6, RoundingMode.HALF_UP);
    }

    /**
     * @param uifAlreadyThisMonth employee UIF already deducted in this pay period, for the monthly cap
     */
    public SessionPay forSession(BigDecimal hourlyRate, int minutes, BigDecimal effectivePayeRate,
                                 BigDecimal uifAlreadyThisMonth) {
        BigDecimal gross = hourlyRate.multiply(BigDecimal.valueOf(minutes)).divide(SIXTY, 2, RoundingMode.HALF_UP);
        return forGross(gross, effectivePayeRate, uifAlreadyThisMonth);
    }

    /** Pay on an amount that isn't clocked time, such as a bonus or milestone payment. */
    public SessionPay forGross(BigDecimal grossAmount, BigDecimal effectivePayeRate, BigDecimal uifAlreadyThisMonth) {
        BigDecimal gross = Money.round(grossAmount);
        BigDecimal paye = Money.round(gross.multiply(effectivePayeRate));
        BigDecimal uifRoom = uifMonthlyCap.subtract(uifAlreadyThisMonth).max(BigDecimal.ZERO);
        BigDecimal uif = Money.round(gross.multiply(uifRate)).min(uifRoom);
        BigDecimal net = gross.subtract(paye).subtract(uif);
        return new SessionPay(gross, paye, Money.round(uif), Money.round(net));
    }

    public BigDecimal uifRate() {
        return uifRate;
    }

    /** Final PAYE for a month, by annualising that month's actual gross. */
    public BigDecimal monthlyPaye(BigDecimal monthGross, LocalDate dob) {
        BigDecimal annualTax = TaxTable2027.annualTax(monthGross.multiply(TWELVE), TaxTable2027.ageAtYearEnd(dob));
        return annualTax.divide(TWELVE, 2, RoundingMode.HALF_UP);
    }
}
