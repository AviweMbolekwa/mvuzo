package com.mvuzo.funding;

import com.mvuzo.auth.Tokens;
import com.mvuzo.common.ApiException;
import com.mvuzo.common.Money;
import com.mvuzo.common.Times;
import com.mvuzo.employer.Directory;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Lenders, their offers to employers, and the agreement ("facility") early pay is funded under.
 * The lender's money goes straight from the lender to the worker, and the employer pays the lender
 * back. Mvuzo only gives the instructions and keeps the records.
 */
// An offer goes OFFERED -> ACTIVE (the employer accepted) -> ENDED,
// or OFFERED -> DECLINED (the employer said no) / WITHDRAWN (the lender took it back)
@Service
public class FundingService {

    // A credit provider with an account. PENDING until Mvuzo staff have checked its registration.
    public record Lender(UUID id, String name, String ncrNumber, String contactEmail, String status,
                         Instant createdAt, Instant verifiedAt) {}

    // An offer or agreement between one lender and one employer
    public record Facility(UUID id, UUID employerId, String employerName, UUID lenderId, String lenderName,
                           String lenderNcrNumber, String lenderStatus, String status, BigDecimal limit,
                           BigDecimal fee, int repayDay, boolean paused, Instant createdAt, Instant acceptedAt) {}

    // One month of early pay under an agreement. state is OPEN (the month isn't over), DUE, SENDING, REPAID or LATE.
    public record Month(String period, int payouts, BigDecimal paidOut, BigDecimal fees, BigDecimal total,
                        LocalDate dueOn, String state) {}

    // An agreement with its figures: what's owed now, what's left of the limit, and why it's stopped (null = it isn't)
    public record Statement(Facility facility, BigDecimal owed, BigDecimal room, Stop stop, List<Month> months) {}

    // Why a lender's money can't be used right now
    public enum Stop { LENDER_PAUSED, LENDER_NOT_VERIFIED, REPAYMENT_LATE, LIMIT_REACHED }

    // What early pay needs to know: the agreement, what's left of its limit, and whether it's stopped
    public record Terms(Facility facility, BigDecimal room, Stop stop) {}

    // One closed month of an employer's payroll, as totals only
    public record PayrollMonth(String period, int workers, BigDecimal gross, BigDecimal net) {}

    // An employer looking for a lender: totals and repayment record, never a worker's name
    public record Applicant(UUID employerId, String name, int workers, BigDecimal advanceLimitPct,
                            List<PayrollMonth> payroll, int monthsRepaid, int monthsRepaidOnTime, boolean lateNow,
                            boolean offered) {}

    // NCR numbers for credit providers look like NCRCP12345
    private static final Pattern NCR_NUMBER = Pattern.compile("NCRCP\\d{1,8}");
    /** With one or two workers a month's "total" would give away what a person earns, so it isn't shown. */
    static final int SMALLEST_GROUP = 3;

    // Turns one row of the lender table into a Lender
    private static final RowMapper<Lender> LENDER = (rs, i) -> new Lender(
            rs.getObject("id", UUID.class), rs.getString("name"), rs.getString("ncr_number"),
            rs.getString("contact_email"), rs.getString("status"), Times.instant(rs, "created_at"),
            Times.instant(rs, "verified_at"));

    // A facility always comes with the names of both sides
    private static final String FACILITY_SQL = """
            select f.*, e.name as employer_name, l.name as lender_name, l.ncr_number, l.status as lender_status
            from facility f join employer e on e.id = f.employer_id join lender l on l.id = f.lender_id
            """;
    private static final RowMapper<Facility> FACILITY = (rs, i) -> new Facility(
            rs.getObject("id", UUID.class), rs.getObject("employer_id", UUID.class), rs.getString("employer_name"),
            rs.getObject("lender_id", UUID.class), rs.getString("lender_name"), rs.getString("ncr_number"),
            rs.getString("lender_status"), rs.getString("status"), Money.round(rs.getBigDecimal("credit_limit")),
            Money.round(rs.getBigDecimal("fee")), rs.getInt("repay_day"), rs.getBoolean("paused_by_lender"),
            Times.instant(rs, "created_at"), Times.instant(rs, "accepted_at"));

    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final Directory directory;

    public FundingService(JdbcTemplate jdbc, Clock clock, Directory directory) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.directory = directory;
    }

    // ---------- lender accounts ----------

    /** Opens an account. It can't see employers or fund anything until staff verify its NCR registration. */
    @Transactional
    public Directory.Created<Lender> signUp(String name, String ncrNumber, String contactEmail) {
        // Accept "ncrcp 123" as NCRCP123, but nothing that isn't a credit provider's number
        String number = ncrNumber.replace(" ", "").toUpperCase(java.util.Locale.ROOT);
        if (!NCR_NUMBER.matcher(number).matches()) {
            throw ApiException.badRequest("invalid_ncr_number", "Enter your NCR registration number, such as NCRCP12345");
        }
        return createLender(name, number, contactEmail);
    }

    // Save a new lender and make its sign-in key (the demo uses this directly, with a made-up number)
    @Transactional
    public Directory.Created<Lender> createLender(String name, String ncrNumber, String contactEmail) {
        String key = Tokens.newToken("lnd");
        try {
            // Only the key's fingerprint is stored
            UUID id = jdbc.queryForObject("""
                    insert into lender(name, ncr_number, contact_email, api_key_hash, created_at)
                    values (?, ?, ?, ?, ?) returning id""", UUID.class,
                    name.trim(), ncrNumber, contactEmail.trim(), Tokens.hash(key), Times.db(clock.instant()));
            return new Directory.Created<>(lender(id), key);
        } catch (DuplicateKeyException e) {
            // Each registered lender has one account
            throw ApiException.conflict("already_registered", "There is already an account for " + ncrNumber);
        }
    }

    // Staff decision: VERIFIED after checking the NCR register, or SUSPENDED
    @Transactional
    public Lender setStatus(UUID lenderId, String status) {
        if (!status.equals("VERIFIED") && !status.equals("SUSPENDED")) {
            throw ApiException.badRequest("bad_status", "status must be VERIFIED or SUSPENDED");
        }
        // Keep the date of the first check
        int changed = jdbc.update("""
                update lender set status = ?, verified_at = case when ? = 'VERIFIED' then coalesce(verified_at, ?)
                                                                 else verified_at end where id = ?""",
                status, status, Times.db(clock.instant()), lenderId);
        if (changed == 0) throw ApiException.notFound("Lender");
        return lender(lenderId);
    }

    // Load one lender
    public Lender lender(UUID id) {
        return jdbc.query("select * from lender where id = ?", LENDER, id).stream().findFirst()
                .orElseThrow(() -> ApiException.notFound("Lender"));
    }

    // Every lender, those waiting to be checked first
    public List<Lender> lenders() {
        return jdbc.query("select * from lender order by status = 'PENDING' desc, created_at desc", LENDER);
    }

    // Which lender a key belongs to (null if none)
    public UUID lenderIdForKey(String key) {
        return jdbc.query("select id from lender where api_key_hash = ?",
                (rs, i) -> rs.getObject(1, UUID.class), Tokens.hash(key)).stream().findFirst().orElse(null);
    }

    // ---------- what a lender does ----------

    /** Employers who agreed to be seen and have no lender yet. Only a verified lender may look. */
    public List<Applicant> applicants(UUID lenderId) {
        if (!lender(lenderId).status().equals("VERIFIED")) return List.of();
        List<Applicant> found = new ArrayList<>();
        List<UUID> ids = jdbc.queryForList("""
                select e.id from employer e where e.seeking_funding
                and not exists (select 1 from facility f where f.employer_id = e.id and f.status = 'ACTIVE')
                order by e.name limit 100""", UUID.class);
        for (UUID id : ids) found.add(applicant(id, lenderId));
        return found;
    }

    // One employer's totals and repayment record
    private Applicant applicant(UUID employerId, UUID lenderId) {
        Directory.Employer e = directory.employer(employerId);
        Integer workers = jdbc.queryForObject("select count(*) from worker where employer_id = ? and active",
                Integer.class, employerId);
        // The last 6 approved months, leaving out any month with too few people to stay anonymous
        List<PayrollMonth> payroll = jdbc.query("""
                select r.pay_period, count(*) as workers, sum(l.gross) as gross,
                       sum(l.gross - l.paye_final - l.uif) as net
                from payroll_run r join payroll_line l on l.run_id = r.id
                where r.employer_id = ? and r.status = 'APPROVED'
                group by r.pay_period having count(*) >= ? order by r.pay_period desc limit 6""",
                (rs, i) -> new PayrollMonth(rs.getString("pay_period"), rs.getInt("workers"),
                        Money.round(rs.getBigDecimal("gross")), Money.round(rs.getBigDecimal("net"))),
                employerId, SMALLEST_GROUP);
        // Every month this employer has repaid to any lender: how many, and how many by the due date
        int repaid = 0, onTime = 0;
        for (Map<String, Object> row : jdbc.queryForList("""
                select r.pay_period, f.repay_day, r.settled_at at time zone 'Africa/Johannesburg' as settled
                from repayment r join facility f on f.id = r.facility_id
                where f.employer_id = ? and r.status = 'SETTLED'""", employerId)) {
            repaid++;
            LocalDate due = dueOn(YearMonth.parse((String) row.get("pay_period")), (Integer) row.get("repay_day"));
            if (!((java.sql.Timestamp) row.get("settled")).toLocalDateTime().toLocalDate().isAfter(due)) onTime++;
        }
        // Whether this lender already has an offer waiting
        Boolean offered = jdbc.queryForObject("""
                select exists(select 1 from facility where employer_id = ? and lender_id = ? and status = 'OFFERED')""",
                Boolean.class, employerId, lenderId);
        return new Applicant(employerId, e.name(), workers == null ? 0 : workers, e.advanceLimitPct(), payroll, repaid,
                onTime, isLate(employerId), Boolean.TRUE.equals(offered));
    }

    // Offer to fund an employer's early pay
    @Transactional
    public Facility offer(UUID lenderId, UUID employerId, BigDecimal limit, BigDecimal fee, int repayDay) {
        // Only a lender whose registration was checked may offer credit
        if (!lender(lenderId).status().equals("VERIFIED")) {
            throw ApiException.unprocessable("not_verified", "Your NCR registration must be verified before you can make offers");
        }
        // The employer must still be looking (an employer who isn't looking is treated as if it doesn't exist)
        lockEmployer(employerId);
        Boolean open = jdbc.queryForObject("""
                select seeking_funding and not exists (select 1 from facility f where f.employer_id = e.id
                       and f.status = 'ACTIVE') from employer e where id = ?""", Boolean.class, employerId);
        if (!Boolean.TRUE.equals(open)) throw ApiException.notFound("Employer");
        try {
            UUID id = jdbc.queryForObject("""
                    insert into facility(employer_id, lender_id, status, credit_limit, fee, repay_day, created_at)
                    values (?, ?, 'OFFERED', ?, ?, ?, ?) returning id""", UUID.class,
                    employerId, lenderId, Money.round(limit), Money.round(fee), repayDay, Times.db(clock.instant()));
            return facility(id);
        } catch (DuplicateKeyException e) {
            throw ApiException.conflict("already_offered", "You already have an offer waiting. Withdraw it to make a new one.");
        }
    }

    // Take back an offer the employer hasn't answered
    @Transactional
    public void withdraw(UUID lenderId, UUID facilityId) {
        int changed = jdbc.update(
                "update facility set status = 'WITHDRAWN' where id = ? and lender_id = ? and status = 'OFFERED'",
                facilityId, lenderId);
        if (changed == 0) throw ApiException.notFound("Open offer");
    }

    /** Stops or restarts new payouts. Money already paid out is still owed. */
    @Transactional
    public void setPaused(UUID lenderId, UUID facilityId, boolean paused) {
        int changed = jdbc.update(
                "update facility set paused_by_lender = ? where id = ? and lender_id = ? and status = 'ACTIVE'",
                paused, facilityId, lenderId);
        if (changed == 0) throw ApiException.notFound("Agreement");
    }

    // ---------- what an employer does ----------

    /** The employer's consent to show verified lenders its payroll totals. Taking it back turns down open offers. */
    @Transactional
    public void setSeeking(UUID employerId, boolean seeking) {
        lockEmployer(employerId);
        if (seeking && active(employerId) != null) {
            throw ApiException.conflict("already_funded", "End your current agreement before looking for another lender");
        }
        jdbc.update("update employer set seeking_funding = ? where id = ?", seeking, employerId);
        if (!seeking) {
            jdbc.update("update facility set status = 'DECLINED' where employer_id = ? and status = 'OFFERED'", employerId);
        }
    }

    // Accept an offer: from now on this lender funds early pay. Any other offers are turned down.
    @Transactional
    public Facility accept(UUID employerId, UUID facilityId) {
        // One decision at a time per employer
        lockEmployer(employerId);
        Facility f = lockOf(employerId, facilityId);
        if (!f.status().equals("OFFERED")) throw ApiException.conflict("not_open", "This offer is no longer open");
        if (!f.lenderStatus().equals("VERIFIED")) {
            throw ApiException.unprocessable("lender_not_verified", f.lenderName() + " isn't verified right now");
        }
        if (active(employerId) != null) {
            throw ApiException.conflict("already_funded", "End your current agreement before accepting another offer");
        }
        // Moving to a new lender is no way around a late repayment
        if (isLate(employerId)) {
            throw ApiException.unprocessable("repayment_late", "Pay your late repayment before accepting a new offer");
        }
        jdbc.update("update facility set status = 'ACTIVE', accepted_at = ? where id = ?", Times.db(clock.instant()), facilityId);
        // Stop showing the employer to other lenders
        stopLooking(employerId, facilityId);
        return facility(facilityId);
    }

    // After accepting: no longer looking, and every other open offer is turned down
    private void stopLooking(UUID employerId, UUID accepted) {
        jdbc.update("update employer set seeking_funding = false where id = ?", employerId);
        jdbc.update("update facility set status = 'DECLINED' where employer_id = ? and status = 'OFFERED' and id <> ?",
                employerId, accepted);
    }

    // Turn down an offer
    @Transactional
    public void decline(UUID employerId, UUID facilityId) {
        int changed = jdbc.update(
                "update facility set status = 'DECLINED' where id = ? and employer_id = ? and status = 'OFFERED'",
                facilityId, employerId);
        if (changed == 0) throw ApiException.notFound("Open offer");
    }

    /** Back to the employer's own money for new payouts. Whatever was already paid out is still owed. */
    @Transactional
    public void end(UUID employerId) {
        int changed = jdbc.update(
                "update facility set status = 'ENDED', ended_at = ? where employer_id = ? and status = 'ACTIVE'",
                Times.db(clock.instant()), employerId);
        if (changed == 0) throw ApiException.notFound("Agreement");
    }

    // ---------- used by early pay ----------

    /** The terms early pay is funded under now, or null when the employer funds it. */
    public Terms terms(UUID employerId) {
        Facility f = active(employerId);
        return f == null ? null : termsOf(f);
    }

    /**
     * The same, holding the agreement's row until the transaction ends. Payouts under one agreement
     * then run one at a time, so two workers can't both take the last of the limit.
     */
    @Transactional
    public Terms lockTerms(UUID employerId) {
        List<UUID> ids = jdbc.queryForList(
                "select id from facility where employer_id = ? and status = 'ACTIVE' for update", UUID.class, employerId);
        return ids.isEmpty() ? null : termsOf(facility(ids.get(0)));
    }

    // What's left of the limit, and the first reason (if any) that new payouts are stopped
    private Terms termsOf(Facility f) {
        BigDecimal room = f.limit().subtract(owed(f.id())).max(Money.ZERO);
        Stop stop = null;
        if (!f.lenderStatus().equals("VERIFIED")) stop = Stop.LENDER_NOT_VERIFIED;
        else if (isLate(f.employerId())) stop = Stop.REPAYMENT_LATE;
        else if (f.paused()) stop = Stop.LENDER_PAUSED;
        else if (room.compareTo(f.fee()) <= 0) stop = Stop.LIMIT_REACHED;
        return new Terms(f, room, stop);
    }

    /** Paid out or on its way, fees included, less what was paid back. */
    public BigDecimal owed(UUID facilityId) {
        return Money.round(jdbc.queryForObject("""
                select (select coalesce(sum(amount + fee), 0) from payout
                        where facility_id = ? and status in ('PENDING', 'SETTLED'))
                     - (select coalesce(sum(amount), 0) from repayment where facility_id = ? and status = 'SETTLED')""",
                BigDecimal.class, facilityId, facilityId));
    }

    /** True when any month's early pay, from any lender, is still unpaid after its due date. */
    public boolean isLate(UUID employerId) {
        LocalDate today = today();
        return jdbc.query("""
                select distinct p.pay_period, f.repay_day from payout p join facility f on f.id = p.facility_id
                where f.employer_id = ? and p.status = 'SETTLED' and not exists (
                    select 1 from repayment r where r.facility_id = f.id and r.pay_period = p.pay_period
                    and r.status = 'SETTLED')""",
                (rs, i) -> dueOn(YearMonth.parse(rs.getString("pay_period")), rs.getInt("repay_day")), employerId)
                .stream().anyMatch(today::isAfter);
    }

    // A month's early pay is due on the agreed day of the next month
    static LocalDate dueOn(YearMonth period, int repayDay) {
        return period.plusMonths(1).atDay(repayDay);
    }

    // ---------- looking things up ----------

    // Offers waiting for this employer's answer
    public List<Facility> offersTo(UUID employerId) {
        return jdbc.query(FACILITY_SQL + "where f.employer_id = ? and f.status = 'OFFERED' order by f.fee, f.credit_limit desc",
                FACILITY, employerId);
    }

    // Offers this lender is waiting to hear about
    public List<Facility> offersFrom(UUID lenderId) {
        return jdbc.query(FACILITY_SQL + "where f.lender_id = ? and f.status = 'OFFERED' order by f.created_at desc",
                FACILITY, lenderId);
    }

    // Every agreement this employer has had, the current one first
    public List<Statement> statementsForEmployer(UUID employerId) {
        return jdbc.query(FACILITY_SQL + """
                where f.employer_id = ? and f.status in ('ACTIVE', 'ENDED')
                order by f.status, f.accepted_at desc""", FACILITY, employerId).stream().map(this::statement).toList();
    }

    // Every agreement this lender has had, the current ones first
    public List<Statement> statementsForLender(UUID lenderId) {
        return jdbc.query(FACILITY_SQL + """
                where f.lender_id = ? and f.status in ('ACTIVE', 'ENDED')
                order by f.status, f.accepted_at desc""", FACILITY, lenderId).stream().map(this::statement).toList();
    }

    // An agreement with what's owed, month by month. Totals only: no worker is named.
    public Statement statement(Facility f) {
        Terms t = termsOf(f);
        YearMonth now = Times.period(clock.instant());
        List<Month> months = jdbc.query("""
                select p.pay_period, count(*) as payouts, sum(p.amount) as paid_out, sum(p.fee) as fees,
                       (select r.status from repayment r where r.facility_id = p.facility_id
                        and r.pay_period = p.pay_period and r.status in ('PENDING', 'SETTLED')) as repayment
                from payout p where p.facility_id = ? and p.status = 'SETTLED'
                group by p.facility_id, p.pay_period order by p.pay_period desc""", (rs, i) -> {
            YearMonth period = YearMonth.parse(rs.getString("pay_period"));
            LocalDate due = dueOn(period, f.repayDay());
            String repayment = rs.getString("repayment");
            String state = "SETTLED".equals(repayment) ? "REPAID"
                    : "PENDING".equals(repayment) ? "SENDING"
                    : !period.isBefore(now) ? "OPEN"
                    : today().isAfter(due) ? "LATE" : "DUE";
            BigDecimal paidOut = Money.round(rs.getBigDecimal("paid_out")), fees = Money.round(rs.getBigDecimal("fees"));
            return new Month(period.toString(), rs.getInt("payouts"), paidOut, fees, paidOut.add(fees), due, state);
        }, f.id());
        // An ended agreement takes no new payouts, so there is nothing to stop
        return new Statement(f, owed(f.id()), t.room(),
                f.status().equals("ACTIVE") ? t.stop() : null, months);
    }

    // Load one offer or agreement
    public Facility facility(UUID id) {
        return jdbc.query(FACILITY_SQL + "where f.id = ?", FACILITY, id).stream().findFirst()
                .orElseThrow(() -> ApiException.notFound("Offer"));
    }

    // Load and lock one, but only if it belongs to this employer
    Facility lockOf(UUID employerId, UUID facilityId) {
        List<UUID> ids = jdbc.queryForList("select id from facility where id = ? and employer_id = ? for update",
                UUID.class, facilityId, employerId);
        if (ids.isEmpty()) throw ApiException.notFound("Offer");
        return facility(facilityId);
    }

    // The employer's current agreement, or null
    private Facility active(UUID employerId) {
        return jdbc.query(FACILITY_SQL + "where f.employer_id = ? and f.status = 'ACTIVE'", FACILITY, employerId)
                .stream().findFirst().orElse(null);
    }

    // Hold the employer's row so its funding decisions happen one at a time
    private void lockEmployer(UUID employerId) {
        if (jdbc.queryForList("select id from employer where id = ? for update", UUID.class, employerId).isEmpty()) {
            throw ApiException.notFound("Employer");
        }
    }

    // Today's date in South Africa
    private LocalDate today() {
        return LocalDate.ofInstant(clock.instant(), Times.SA);
    }
}
