package com.mvuzo.work;

import com.mvuzo.common.ApiException;
import com.mvuzo.common.Money;
import com.mvuzo.common.Times;
import com.mvuzo.employer.Directory;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Urgent shifts a manager posts when someone calls in sick. Off-duty workers see them in the app and
 * the first to claim one gets it. The shift's pay and bonus are paid in full when they clock out.
 */
// A shift's status goes OPEN -> CLAIMED -> COMPLETED, or it can be CANCELLED before it starts
@Service
public class OpenShiftService {
    /** How early a worker may clock in to a claimed shift. */
    static final Duration EARLY_CLOCK_IN = Duration.ofMinutes(30);

    // Everything about one open shift, as the screens show it.
    // expired = it ended without anyone working it.
    public record OpenShift(UUID id, UUID siteId, String siteName, Instant startsAt, Instant endsAt, BigDecimal bonus,
                            String note, String status, UUID claimedBy, String claimedByName, Instant claimedAt,
                            UUID sessionId, Instant createdAt, boolean expired) {}

    // A newly posted shift, and how many off-duty workers can see it
    public record Posted(OpenShift shift, int notified) {}

    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final Directory directory;

    public OpenShiftService(JdbcTemplate jdbc, Clock clock, Directory directory) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.directory = directory;
    }

    // Turns one database row into an OpenShift
    private RowMapper<OpenShift> mapper() {
        Instant now = clock.instant();
        return (rs, i) -> {
            Instant ends = Times.instant(rs, "ends_at");
            String status = rs.getString("status");
            return new OpenShift(rs.getObject("id", UUID.class), rs.getObject("site_id", UUID.class),
                    rs.getString("site_name"), Times.instant(rs, "starts_at"), ends, Money.round(rs.getBigDecimal("bonus")),
                    rs.getString("note"), status, rs.getObject("claimed_by", UUID.class), rs.getString("claimed_by_name"),
                    Times.instant(rs, "claimed_at"), rs.getObject("session_id", UUID.class), Times.instant(rs, "created_at"),
                    // Expired: still open (or claimed but never clocked in to) and its end time has passed
                    (status.equals("OPEN") || (status.equals("CLAIMED") && rs.getObject("session_id") == null))
                            && !ends.isAfter(now));
        };
    }

    // The start of every query here: the shift, its site's name, and the name of whoever claimed it
    private static final String SELECT = """
            select o.*, s.name as site_name, w.full_name as claimed_by_name
            from open_shift o join site s on s.id = o.site_id left join worker w on w.id = o.claimed_by
            """;

    // The employer posts a new open shift
    @Transactional
    public Posted post(UUID employerId, UUID siteId, Instant startsAt, Instant endsAt, BigDecimal bonus, String note) {
        // Make sure the site belongs to this employer
        directory.site(siteId, employerId);
        Instant now = clock.instant();
        // Check the times make sense
        if (!endsAt.isAfter(startsAt)) {
            throw ApiException.badRequest("invalid_times", "The shift must end after it starts");
        }
        if (Duration.between(startsAt, endsAt).compareTo(ClockService.MAX_SHIFT) > 0) {
            throw ApiException.badRequest("invalid_times", "A shift can be at most 16 hours");
        }
        if (!endsAt.isAfter(now)) {
            throw ApiException.badRequest("invalid_times", "That shift has already ended");
        }
        if (startsAt.isAfter(now.plus(Duration.ofDays(14)))) {
            throw ApiException.badRequest("invalid_times", "Post shifts up to 14 days ahead");
        }
        // Save it as OPEN (no bonus means R0; an empty note is stored as nothing)
        UUID id = jdbc.queryForObject("""
                insert into open_shift(employer_id, site_id, starts_at, ends_at, bonus, note, status, created_at)
                values (?, ?, ?, ?, ?, ?, 'OPEN', ?) returning id""", UUID.class, employerId, siteId,
                Times.db(startsAt), Times.db(endsAt), Money.round(bonus == null ? BigDecimal.ZERO : bonus),
                note == null || note.isBlank() ? null : note.trim(), Times.db(now));
        // Count the active workers who aren't clocked in right now: they're the ones who can take it
        Integer eligible = jdbc.queryForObject("""
                select count(*) from worker w where w.employer_id = ? and w.active
                and not exists (select 1 from work_session s where s.worker_id = w.id and s.ended_at is null)""",
                Integer.class, employerId);
        return new Posted(find(employerId, id), eligible == null ? 0 : eligible);
    }

    // The employer's 40 most recent open shifts
    public List<OpenShift> forEmployer(UUID employerId) {
        return jdbc.query(SELECT + " where o.employer_id = ? order by o.starts_at desc limit 40", mapper(), employerId);
    }

    /** Open shifts the worker can still take, and the ones they've claimed that haven't finished. */
    public List<OpenShift> forWorker(UUID workerId) {
        Directory.Worker w = directory.worker(workerId);
        return jdbc.query(SELECT + """
                 where o.employer_id = ? and o.ends_at > ?
                   and (o.status = 'OPEN' or (o.status = 'CLAIMED' and o.claimed_by = ?))
                 order by o.starts_at""", mapper(), w.employerId(), Times.db(clock.instant()), workerId);
    }

    // A worker takes an open shift (first come, first served)
    @Transactional
    public OpenShift claim(UUID workerId, UUID shiftId) {
        // Lock the worker so their requests run one at a time
        Directory.Worker worker = directory.lockWorker(workerId);
        // Load the shift and lock it ("for update"), so two workers can't claim it at the same moment
        OpenShift shift = jdbc.query(SELECT + " where o.id = ? and o.employer_id = ? for update of o", mapper(),
                shiftId, worker.employerId()).stream().findFirst().orElseThrow(() -> ApiException.notFound("Shift"));
        // Someone got there first, or the manager cancelled it
        if (!shift.status().equals("OPEN")) {
            throw ApiException.conflict("already_taken", shift.status().equals("CANCELLED")
                    ? "This shift was cancelled." : "Someone else already took this shift.");
        }
        // Too late: it has already ended
        if (shift.expired()) {
            throw ApiException.unprocessable("expired", "This shift has already ended.");
        }
        // The worker is on a shift right now
        Boolean clockedIn = jdbc.queryForObject(
                "select exists(select 1 from work_session where worker_id = ? and ended_at is null)", Boolean.class, workerId);
        if (Boolean.TRUE.equals(clockedIn)) {
            throw ApiException.unprocessable("on_shift", "Clock out of your current shift before taking another.");
        }
        // The worker already claimed another shift at an overlapping time
        Boolean overlaps = jdbc.queryForObject("""
                select exists(select 1 from open_shift where claimed_by = ? and status = 'CLAIMED'
                              and starts_at < ? and ends_at > ?)""", Boolean.class,
                workerId, Times.db(shift.endsAt()), Times.db(shift.startsAt()));
        if (Boolean.TRUE.equals(overlaps)) {
            throw ApiException.unprocessable("overlap", "You already have a shift at that time.");
        }
        // All good: the shift is theirs
        jdbc.update("update open_shift set status = 'CLAIMED', claimed_by = ?, claimed_at = ? where id = ?",
                workerId, Times.db(clock.instant()), shiftId);
        return find(worker.employerId(), shiftId);
    }

    // The employer cancels an open shift
    @Transactional
    public OpenShift cancel(UUID employerId, UUID shiftId) {
        // Load and lock the shift
        OpenShift shift = jdbc.query(SELECT + " where o.id = ? and o.employer_id = ? for update of o", mapper(),
                shiftId, employerId).stream().findFirst().orElseThrow(() -> ApiException.notFound("Shift"));
        // Someone is already working it (or finished it): too late to cancel
        if (shift.sessionId() != null || shift.status().equals("COMPLETED")) {
            throw ApiException.unprocessable("started", "This shift has started. It can't be cancelled.");
        }
        // Already cancelled: nothing to do
        if (shift.status().equals("CANCELLED")) return shift;
        // Cancel it, and free the worker who had claimed it
        jdbc.update("update open_shift set status = 'CANCELLED', claimed_by = null, claimed_at = null where id = ?", shiftId);
        return find(employerId, shiftId);
    }

    /** A shift this worker claimed at this site that they can clock in to now. */
    // (it has started, or starts within the next 30 minutes, and hasn't ended)
    UUID claimableAt(UUID workerId, UUID siteId, Instant at) {
        return jdbc.query("""
                select id from open_shift
                where claimed_by = ? and site_id = ? and status = 'CLAIMED' and session_id is null
                  and starts_at <= ? and ends_at > ?
                order by starts_at limit 1""", (rs, i) -> rs.getObject(1, UUID.class),
                workerId, siteId, Times.db(at.plus(EARLY_CLOCK_IN)), Times.db(at)).stream().findFirst().orElse(null);
    }

    // Load one shift of this employer (or answer 404 Not Found)
    OpenShift find(UUID employerId, UUID id) {
        return jdbc.query(SELECT + " where o.id = ? and o.employer_id = ?", mapper(), id, employerId)
                .stream().findFirst().orElseThrow(() -> ApiException.notFound("Shift"));
    }

    // The bonus on a shift
    BigDecimal bonus(UUID shiftId) {
        return Money.round(jdbc.queryForObject("select bonus from open_shift where id = ?", BigDecimal.class, shiftId));
    }
}
