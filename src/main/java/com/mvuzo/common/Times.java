package com.mvuzo.common;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.ZoneOffset;

// Helpers for dates and times
public final class Times {
    /** Pay periods and shift days follow South African time. */
    public static final ZoneId SA = ZoneId.of("Africa/Johannesburg");

    // Nobody needs to create a Times object; we only use its static methods
    private Times() {}

    // Turn a moment in time into the form the database expects (stored in UTC)
    public static OffsetDateTime db(Instant instant) {
        return instant == null ? null : OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    // Read a moment in time from a database row (or null if the column is empty)
    public static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime t = rs.getObject(column, OffsetDateTime.class);
        return t == null ? null : t.toInstant();
    }

    // Which pay month a moment belongs to, using South African time
    // (so 23:30 on 31 March in Johannesburg still counts as March)
    public static YearMonth period(Instant instant) {
        return YearMonth.from(instant.atZone(SA));
    }

    // Read a pay month written as text, such as "2026-11"
    public static YearMonth parsePeriod(String value) {
        try {
            return YearMonth.parse(value);
        } catch (RuntimeException e) {
            // Badly written: tell the user what it should look like
            throw ApiException.badRequest("invalid_period", "Pay period must look like 2026-11");
        }
    }
}
