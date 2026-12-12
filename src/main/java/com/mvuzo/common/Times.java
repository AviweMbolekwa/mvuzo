package com.mvuzo.common;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.ZoneOffset;

public final class Times {
    /** Pay periods and shift days follow South African time. */
    public static final ZoneId SA = ZoneId.of("Africa/Johannesburg");

    private Times() {}

    public static OffsetDateTime db(Instant instant) {
        return instant == null ? null : OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    public static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime t = rs.getObject(column, OffsetDateTime.class);
        return t == null ? null : t.toInstant();
    }

    public static YearMonth period(Instant instant) {
        return YearMonth.from(instant.atZone(SA));
    }

    public static YearMonth parsePeriod(String value) {
        try {
            return YearMonth.parse(value);
        } catch (RuntimeException e) {
            throw ApiException.badRequest("invalid_period", "Pay period must look like 2026-11");
        }
    }
}
