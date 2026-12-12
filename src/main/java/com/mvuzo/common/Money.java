package com.mvuzo.common;

import java.math.BigDecimal;
import java.math.RoundingMode;

/** Rand amounts: always BigDecimal, two decimals, half-up rounding. */
public final class Money {
    public static final BigDecimal ZERO = new BigDecimal("0.00");

    private Money() {}

    public static BigDecimal of(String value) {
        return new BigDecimal(value).setScale(2, RoundingMode.HALF_UP);
    }

    public static BigDecimal round(BigDecimal value) {
        return value.setScale(2, RoundingMode.HALF_UP);
    }

    /** Rounds down, so a limit is never more than the worker has earned. */
    public static BigDecimal floor(BigDecimal value) {
        return value.setScale(2, RoundingMode.FLOOR);
    }

    public static BigDecimal orZero(BigDecimal value) {
        return value == null ? ZERO : round(value);
    }
}
