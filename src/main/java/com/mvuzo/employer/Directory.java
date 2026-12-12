package com.mvuzo.employer;

import com.mvuzo.auth.Tokens;
import com.mvuzo.common.ApiException;
import com.mvuzo.common.Money;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Employers, sites and workers. */
@Service
public class Directory {

    public record Employer(UUID id, String name, BigDecimal advanceLimitPct, BigDecimal payoutFee, BigDecimal minPayout,
                           boolean sdlLiable, String address) {}

    public record Site(UUID id, UUID employerId, String name, double lat, double lng, int radiusM) {}

    public record Worker(UUID id, UUID employerId, String fullName, BigDecimal hourlyRate,
                         BigDecimal expectedMonthlyHours, LocalDate dateOfBirth, String bankName,
                         String accountLast4, boolean active, String occupation) {}

    public record Created<T>(T value, String secret) {}

    private static final RowMapper<Employer> EMPLOYER = (rs, i) -> new Employer(
            rs.getObject("id", UUID.class), rs.getString("name"), rs.getBigDecimal("advance_limit_pct"),
            Money.round(rs.getBigDecimal("payout_fee")), Money.round(rs.getBigDecimal("min_payout")),
            rs.getBoolean("sdl_liable"), rs.getString("address"));

    private static final RowMapper<Site> SITE = (rs, i) -> new Site(
            rs.getObject("id", UUID.class), rs.getObject("employer_id", UUID.class), rs.getString("name"),
            rs.getDouble("lat"), rs.getDouble("lng"), rs.getInt("radius_m"));

    public static final RowMapper<Worker> WORKER = (rs, i) -> new Worker(
            rs.getObject("id", UUID.class), rs.getObject("employer_id", UUID.class), rs.getString("full_name"),
            Money.round(rs.getBigDecimal("hourly_rate")), rs.getBigDecimal("expected_monthly_hours"),
            rs.getObject("date_of_birth", LocalDate.class), rs.getString("bank_name"),
            rs.getString("account_last4"), rs.getBoolean("active"), rs.getString("occupation"));

    private final JdbcTemplate jdbc;

    public Directory(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional
    public Created<Employer> createEmployer(String name, BigDecimal advanceLimitPct, BigDecimal payoutFee,
                                            BigDecimal minPayout) {
        String apiKey = Tokens.newToken("emp");
        UUID id = jdbc.queryForObject("""
                insert into employer(name, api_key_hash, advance_limit_pct, payout_fee, min_payout)
                values (?, ?, ?, ?, ?) returning id""", UUID.class,
                name, Tokens.hash(apiKey), advanceLimitPct, payoutFee, minPayout);
        return new Created<>(employer(id), apiKey);
    }

    @Transactional
    public Site createSite(UUID employerId, String name, double lat, double lng, int radiusM) {
        UUID id = jdbc.queryForObject(
                "insert into site(employer_id, name, lat, lng, radius_m) values (?, ?, ?, ?, ?) returning id",
                UUID.class, employerId, name, lat, lng, radiusM);
        return site(id, employerId);
    }

    @Transactional
    public Created<Worker> createWorker(UUID employerId, String fullName, BigDecimal hourlyRate,
                                        BigDecimal expectedMonthlyHours, LocalDate dateOfBirth,
                                        String bankName, String accountLast4) {
        return createWorker(employerId, fullName, "General worker", hourlyRate, expectedMonthlyHours, dateOfBirth,
                bankName, accountLast4);
    }

    @Transactional
    public Created<Worker> createWorker(UUID employerId, String fullName, String occupation, BigDecimal hourlyRate,
                                        BigDecimal expectedMonthlyHours, LocalDate dateOfBirth,
                                        String bankName, String accountLast4) {
        String token = Tokens.newToken("wrk");
        UUID id = jdbc.queryForObject("""
                insert into worker(employer_id, full_name, occupation, token_hash, hourly_rate, expected_monthly_hours,
                                   date_of_birth, bank_name, account_last4)
                values (?, ?, ?, ?, ?, ?, ?, ?, ?) returning id""", UUID.class,
                employerId, fullName, occupation == null || occupation.isBlank() ? "General worker" : occupation.trim(),
                Tokens.hash(token), hourlyRate, expectedMonthlyHours, dateOfBirth, bankName, accountLast4);
        return new Created<>(worker(id), token);
    }

    /** Printed on every payslip. */
    @Transactional
    public Employer updateAddress(UUID employerId, String address) {
        jdbc.update("update employer set address = ? where id = ?", address == null ? "" : address.trim(), employerId);
        return employer(employerId);
    }

    @Transactional
    public Employer updateSettings(UUID employerId, BigDecimal advanceLimitPct, BigDecimal payoutFee,
                                   BigDecimal minPayout, boolean sdlLiable) {
        jdbc.update("""
                update employer set advance_limit_pct = ?, payout_fee = ?, min_payout = ?, sdl_liable = ?
                where id = ?""", advanceLimitPct, payoutFee, minPayout, sdlLiable, employerId);
        return employer(employerId);
    }

    /** For a lost or changed phone: the old token stops working at once. */
    @Transactional
    public String resetWorkerToken(UUID employerId, UUID workerId) {
        Worker w = workerOf(employerId, workerId);
        String token = Tokens.newToken("wrk");
        jdbc.update("update worker set token_hash = ? where id = ?", Tokens.hash(token), w.id());
        return token;
    }

    @Transactional
    public Worker setActive(UUID employerId, UUID workerId, boolean active) {
        Worker w = workerOf(employerId, workerId);
        Boolean clockedIn = jdbc.queryForObject(
                "select exists(select 1 from work_session where worker_id = ? and ended_at is null)", Boolean.class, w.id());
        if (!active && Boolean.TRUE.equals(clockedIn)) {
            throw ApiException.unprocessable("clocked_in", w.fullName() + " is clocked in. Wait until they clock out.");
        }
        jdbc.update("update worker set active = ? where id = ?", active, w.id());
        return worker(w.id());
    }

    public Worker workerOf(UUID employerId, UUID workerId) {
        Worker w = worker(workerId);
        if (!w.employerId().equals(employerId)) throw ApiException.notFound("Worker");
        return w;
    }

    public Employer employer(UUID id) {
        return jdbc.query("select * from employer where id = ?", EMPLOYER, id).stream().findFirst()
                .orElseThrow(() -> ApiException.notFound("Employer"));
    }

    public Site site(UUID siteId, UUID employerId) {
        return jdbc.query("select * from site where id = ? and employer_id = ?", SITE, siteId, employerId)
                .stream().findFirst().orElseThrow(() -> ApiException.notFound("Site"));
    }

    public List<Site> sites(UUID employerId) {
        return jdbc.query("select * from site where employer_id = ? order by name", SITE, employerId);
    }

    public Worker worker(UUID id) {
        return jdbc.query("select * from worker where id = ?", WORKER, id).stream().findFirst()
                .orElseThrow(() -> ApiException.notFound("Worker"));
    }

    /** Locks the worker row for the rest of the transaction, so a worker's actions run one at a time. */
    public Worker lockWorker(UUID id) {
        return jdbc.query("select * from worker where id = ? for update", WORKER, id).stream().findFirst()
                .orElseThrow(() -> ApiException.notFound("Worker"));
    }

    public List<Worker> workers(UUID employerId) {
        return jdbc.query("select * from worker where employer_id = ? order by full_name", WORKER, employerId);
    }

    public UUID employerIdForApiKey(String apiKey) {
        return jdbc.query("select id from employer where api_key_hash = ?",
                (rs, i) -> rs.getObject(1, UUID.class), Tokens.hash(apiKey)).stream().findFirst().orElse(null);
    }

    public Worker workerForToken(String token) {
        return jdbc.query("select * from worker where token_hash = ? and active", WORKER, Tokens.hash(token))
                .stream().findFirst().orElse(null);
    }

    public long employerCount() {
        Long n = jdbc.queryForObject("select count(*) from employer", Long.class);
        return n == null ? 0 : n;
    }
}
