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
// Reading and saving the "who and where" of the app: companies, their work sites and their workers
@Service
public class Directory {

    // A company. advanceLimitPct = how much of their earned pay workers may take early (0.5 = 50%);
    // payoutFee = the fee per early payout; minPayout = the smallest early payout; sdlLiable = pays the skills levy
    public record Employer(UUID id, String name, BigDecimal advanceLimitPct, BigDecimal payoutFee, BigDecimal minPayout,
                           boolean sdlLiable, String address) {}

    // A work site: a GPS point and a radius in metres. Workers can only clock in inside that circle.
    public record Site(UUID id, UUID employerId, String name, double lat, double lng, int radiusM) {}

    // A worker. We keep only the last 4 digits of their bank account, never the full number.
    public record Worker(UUID id, UUID employerId, String fullName, BigDecimal hourlyRate,
                         BigDecimal expectedMonthlyHours, LocalDate dateOfBirth, String bankName,
                         String accountLast4, boolean active, String occupation) {}

    // Something newly created, plus its secret key. The secret is shown once and never stored.
    public record Created<T>(T value, String secret) {}

    // Turns one row of the employer table into an Employer
    private static final RowMapper<Employer> EMPLOYER = (rs, i) -> new Employer(
            rs.getObject("id", UUID.class), rs.getString("name"), rs.getBigDecimal("advance_limit_pct"),
            Money.round(rs.getBigDecimal("payout_fee")), Money.round(rs.getBigDecimal("min_payout")),
            rs.getBoolean("sdl_liable"), rs.getString("address"));

    // Turns one row of the site table into a Site
    private static final RowMapper<Site> SITE = (rs, i) -> new Site(
            rs.getObject("id", UUID.class), rs.getObject("employer_id", UUID.class), rs.getString("name"),
            rs.getDouble("lat"), rs.getDouble("lng"), rs.getInt("radius_m"));

    // Turns one row of the worker table into a Worker
    public static final RowMapper<Worker> WORKER = (rs, i) -> new Worker(
            rs.getObject("id", UUID.class), rs.getObject("employer_id", UUID.class), rs.getString("full_name"),
            Money.round(rs.getBigDecimal("hourly_rate")), rs.getBigDecimal("expected_monthly_hours"),
            rs.getObject("date_of_birth", LocalDate.class), rs.getString("bank_name"),
            rs.getString("account_last4"), rs.getBoolean("active"), rs.getString("occupation"));

    private final JdbcTemplate jdbc;

    public Directory(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    // Create a company and its sign-in key
    @Transactional
    public Created<Employer> createEmployer(String name, BigDecimal advanceLimitPct, BigDecimal payoutFee,
                                            BigDecimal minPayout) {
        // A new random key such as "emp_..."
        String apiKey = Tokens.newToken("emp");
        // Save the company with only the key's fingerprint
        UUID id = jdbc.queryForObject("""
                insert into employer(name, api_key_hash, advance_limit_pct, payout_fee, min_payout)
                values (?, ?, ?, ?, ?) returning id""", UUID.class,
                name, Tokens.hash(apiKey), advanceLimitPct, payoutFee, minPayout);
        // Return the company and the key itself (the only time anyone sees it)
        return new Created<>(employer(id), apiKey);
    }

    // Add a work site
    @Transactional
    public Site createSite(UUID employerId, String name, double lat, double lng, int radiusM) {
        UUID id = jdbc.queryForObject(
                "insert into site(employer_id, name, lat, lng, radius_m) values (?, ?, ?, ?, ?) returning id",
                UUID.class, employerId, name, lat, lng, radiusM);
        return site(id, employerId);
    }

    // Add a worker without an occupation: they become a "General worker"
    @Transactional
    public Created<Worker> createWorker(UUID employerId, String fullName, BigDecimal hourlyRate,
                                        BigDecimal expectedMonthlyHours, LocalDate dateOfBirth,
                                        String bankName, String accountLast4) {
        return createWorker(employerId, fullName, "General worker", hourlyRate, expectedMonthlyHours, dateOfBirth,
                bankName, accountLast4);
    }

    // Add a worker and make their personal app link
    @Transactional
    public Created<Worker> createWorker(UUID employerId, String fullName, String occupation, BigDecimal hourlyRate,
                                        BigDecimal expectedMonthlyHours, LocalDate dateOfBirth,
                                        String bankName, String accountLast4) {
        // A new random token such as "wrk_..." for the worker's app link
        String token = Tokens.newToken("wrk");
        // Save the worker with only the token's fingerprint (an empty occupation becomes "General worker")
        UUID id = jdbc.queryForObject("""
                insert into worker(employer_id, full_name, occupation, token_hash, hourly_rate, expected_monthly_hours,
                                   date_of_birth, bank_name, account_last4)
                values (?, ?, ?, ?, ?, ?, ?, ?, ?) returning id""", UUID.class,
                employerId, fullName, occupation == null || occupation.isBlank() ? "General worker" : occupation.trim(),
                Tokens.hash(token), hourlyRate, expectedMonthlyHours, dateOfBirth, bankName, accountLast4);
        // Return the worker and the token itself (the only time anyone sees it)
        return new Created<>(worker(id), token);
    }

    /** Printed on every payslip. */
    @Transactional
    public Employer updateAddress(UUID employerId, String address) {
        jdbc.update("update employer set address = ? where id = ?", address == null ? "" : address.trim(), employerId);
        return employer(employerId);
    }

    // Change the early-pay rules and whether the company pays the skills levy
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
        // Make sure the worker belongs to this employer
        Worker w = workerOf(employerId, workerId);
        // Make a new token and replace the old fingerprint with the new one
        String token = Tokens.newToken("wrk");
        jdbc.update("update worker set token_hash = ? where id = ?", Tokens.hash(token), w.id());
        return token;
    }

    // Switch a worker off (they can no longer sign in) or back on
    @Transactional
    public Worker setActive(UUID employerId, UUID workerId, boolean active) {
        Worker w = workerOf(employerId, workerId);
        // Is the worker on a shift right now?
        Boolean clockedIn = jdbc.queryForObject(
                "select exists(select 1 from work_session where worker_id = ? and ended_at is null)", Boolean.class, w.id());
        // Don't switch off someone in the middle of a shift
        if (!active && Boolean.TRUE.equals(clockedIn)) {
            throw ApiException.unprocessable("clocked_in", w.fullName() + " is clocked in. Wait until they clock out.");
        }
        jdbc.update("update worker set active = ? where id = ?", active, w.id());
        return worker(w.id());
    }

    // Load a worker, but only if they work for this employer (otherwise act as if they don't exist)
    public Worker workerOf(UUID employerId, UUID workerId) {
        Worker w = worker(workerId);
        if (!w.employerId().equals(employerId)) throw ApiException.notFound("Worker");
        return w;
    }

    // Load a company by its id
    public Employer employer(UUID id) {
        return jdbc.query("select * from employer where id = ?", EMPLOYER, id).stream().findFirst()
                .orElseThrow(() -> ApiException.notFound("Employer"));
    }

    // Load a site, but only if it belongs to this employer
    public Site site(UUID siteId, UUID employerId) {
        return jdbc.query("select * from site where id = ? and employer_id = ?", SITE, siteId, employerId)
                .stream().findFirst().orElseThrow(() -> ApiException.notFound("Site"));
    }

    // All of an employer's sites, sorted by name
    public List<Site> sites(UUID employerId) {
        return jdbc.query("select * from site where employer_id = ? order by name", SITE, employerId);
    }

    // Load a worker by their id
    public Worker worker(UUID id) {
        return jdbc.query("select * from worker where id = ?", WORKER, id).stream().findFirst()
                .orElseThrow(() -> ApiException.notFound("Worker"));
    }

    /** Locks the worker row for the rest of the transaction, so a worker's actions run one at a time. */
    public Worker lockWorker(UUID id) {
        return jdbc.query("select * from worker where id = ? for update", WORKER, id).stream().findFirst()
                .orElseThrow(() -> ApiException.notFound("Worker"));
    }

    // All of an employer's workers, sorted by name
    public List<Worker> workers(UUID employerId) {
        return jdbc.query("select * from worker where employer_id = ? order by full_name", WORKER, employerId);
    }

    // Which employer a key belongs to: we hash the key and look for that fingerprint (null if none)
    public UUID employerIdForApiKey(String apiKey) {
        return jdbc.query("select id from employer where api_key_hash = ?",
                (rs, i) -> rs.getObject(1, UUID.class), Tokens.hash(apiKey)).stream().findFirst().orElse(null);
    }

    // Which worker a token belongs to (only active workers; null if none)
    public Worker workerForToken(String token) {
        return jdbc.query("select * from worker where token_hash = ? and active", WORKER, Tokens.hash(token))
                .stream().findFirst().orElse(null);
    }

    // How many companies there are
    public long employerCount() {
        Long n = jdbc.queryForObject("select count(*) from employer", Long.class);
        return n == null ? 0 : n;
    }
}
