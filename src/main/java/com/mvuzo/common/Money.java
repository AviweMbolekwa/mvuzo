package com.mvuzo.common;

import java.math.BigDecimal;
import java.math.RoundingMode;

/** Rand amounts: always BigDecimal, two decimals, half-up rounding. */
// Why BigDecimal and not double? A double can't store 0.10 exactly, so cents would slowly go missing.
public final class Money {
    // R0,00 written with two decimals
    public static final BigDecimal ZERO = new BigDecimal("0.00");

    // Nobody needs to create a Money object; we only use its static methods
    private Money() {}

    // Turn text such as "12.5" into an amount with two decimals (12.50)
    public static BigDecimal of(String value) {
        return new BigDecimal(value).setScale(2, RoundingMode.HALF_UP);
    }

    // Round to cents the way people expect: 0.005 and up rounds up
    public static BigDecimal round(BigDecimal value) {
        return value.setScale(2, RoundingMode.HALF_UP);
    }

    /** Rounds down, so a limit is never more than the worker has earned. */
    public static BigDecimal floor(BigDecimal value) {
        return value.setScale(2, RoundingMode.FLOOR);
    }

    // A missing amount (null) counts as R0,00
    public static BigDecimal orZero(BigDecimal value) {
        return value == null ? ZERO : round(value);
    }
}
