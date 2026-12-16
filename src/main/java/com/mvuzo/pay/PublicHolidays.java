package com.mvuzo.pay;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.MonthDay;
import java.util.Collection;
import java.util.List;
import java.util.TreeSet;
import java.util.Set;

/** South Africa's public holidays, worked out from the Public Holidays Act. */
public final class PublicHolidays {
    private PublicHolidays() {}

    // The holidays that fall on the same date every year
    private static final List<MonthDay> FIXED = List.of(
            MonthDay.of(1, 1),    // New Year's Day
            MonthDay.of(3, 21),   // Human Rights Day
            MonthDay.of(4, 27),   // Freedom Day
            MonthDay.of(5, 1),    // Workers' Day
            MonthDay.of(6, 16),   // Youth Day
            MonthDay.of(8, 9),    // National Women's Day
            MonthDay.of(9, 24),   // Heritage Day
            MonthDay.of(12, 16),  // Day of Reconciliation
            MonthDay.of(12, 25),  // Christmas Day
            MonthDay.of(12, 26)); // Day of Goodwill

    // Every public holiday in a year. declared = extra days the President announced, such as an election day.
    public static Set<LocalDate> of(int year, Collection<LocalDate> declared) {
        Set<LocalDate> days = new TreeSet<>();
        for (MonthDay fixed : FIXED) {
            LocalDate day = fixed.atYear(year);
            days.add(day);
            // A holiday on a Sunday makes the Monday a holiday as well
            if (day.getDayOfWeek() == DayOfWeek.SUNDAY) days.add(day.plusDays(1));
        }
        // Good Friday is 2 days before Easter Sunday, and Family Day is the day after it
        LocalDate easter = easterSunday(year);
        days.add(easter.minusDays(2));
        days.add(easter.plusDays(1));
        for (LocalDate day : declared) {
            if (day.getYear() == year) days.add(day);
        }
        return days;
    }

    // The date of Easter Sunday: a well-known sum (the "anonymous Gregorian" method) that follows the moon's cycle
    static LocalDate easterSunday(int year) {
        int a = year % 19, b = year / 100, c = year % 100;
        int h = (19 * a + b - b / 4 - (b - (b + 8) / 25 + 1) / 3 + 15) % 30;
        int l = (32 + 2 * (b % 4) + 2 * (c / 4) - h - c % 4) % 7;
        int m = (a + 11 * h + 22 * l) / 451;
        int n = h + l - 7 * m + 114;
        return LocalDate.of(year, n / 31, n % 31 + 1);
    }
}
