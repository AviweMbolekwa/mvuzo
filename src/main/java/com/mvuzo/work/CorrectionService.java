package com.mvuzo.work;

import com.mvuzo.common.ApiException;
import com.mvuzo.common.Times;
import com.mvuzo.employer.Directory;
import com.mvuzo.employer.Directory.Site;
import com.mvuzo.employer.Directory.Worker;
import com.mvuzo.work.ClockService.ClockResult;
import com.mvuzo.work.ClockService.OpenSession;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.YearMonth;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Time a worker couldn't record with GPS: a clock-out they forgot, or a shift they couldn't clock in for.
 * Nothing is paid until the manager approves it, and then it goes through the same pay and ledger code
 * as an ordinary clock-out.
 */
// A time fix's status goes PENDING -> APPROVED or REJECTED (or CANCELLED if the worker clocks out themselves)
@Service
public class CorrectionService {

    // One time fix, as the screens show it
    public record Correction(UUID id, UUID workerId, String workerName, String kind, UUID siteId, String siteName,
                             UUID sessionId, Instant startedAt, Instant endedAt, long minutes, String note,
                             String status, String decisionNote, Instant createdAt, Instant decidedAt) {}

    // Workers can only fix time from the last 31 days
    static final Duration HOW_FAR_BACK = Duration.ofDays(31);

    // The start of every query here: the fix, the worker's name and the site's name
    private static final String SELECT = """
            select c.*, w.full_name, s.name as site_name from time_correction c
            join worker w on w.id = c.worker_id join site s on s.id = c.site_id""";

    // Turns one database row into a Correction (minutes = the time between start and end)
    private static final RowMapper<Correction> ROW = (rs, i) -> {
        Instant start = Times.instant(rs, "started_at"), end = Times.instant(rs, "ended_at");
        return new Correction(rs.getObject("id", UUID.class), rs.getObject("worker_id", UUID.class),
                rs.getString("full_name"), rs.getString("kind"), rs.getObject("site_id", UUID.class),
                rs.getString("site_name"), rs.getObject("session_id", UUID.class), start, end,
                Duration.between(start, end).toMinutes(), rs.getString("note"), rs.getString("status"),
                rs.getString("decision_note"), Times.instant(rs, "created_at"), Times.instant(rs, "decided_at"));
    };

    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final Directory directory;
    private final ClockService clockService;

    public CorrectionService(JdbcTemplate jdbc, Clock clock, Directory directory, ClockService clockService) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.directory = directory;
        this.clockService = clockService;
    }

    /** "I forgot to clock out": the worker says when they left. */
    @Transactional
    public Correction forgotClockOut(UUID workerId, Instant endedAt, String note) {
        // Lock the worker and find the shift they're still clocked in to
        Worker worker = directory.lockWorker(workerId);
        OpenSession open = clockService.openSession(workerId);
        // Not clocked in: there's nothing to fix
        if (open == null) {
            throw ApiException.conflict("not_clocked_in", "You're not clocked in, so there's no clock-out to fix.");
        }
        // The time must make sense, and that month's payroll must still be open
        checkTimes(open.startedAt(), endedAt);
        checkMonthOpen(worker.employerId(), Times.period(endedAt));
        // Don't ask twice about the same shift
        Long asked = jdbc.queryForObject(
                "select count(*) from time_correction where session_id = ? and status = 'PENDING'", Long.class, open.id());
        if (asked != null && asked > 0) {
            throw ApiException.conflict("already_asked", "You've already asked about this shift. Your manager will see it.");
        }
        // Save the request for the manager
        return insert(worker, "FORGOT_OUT", open.siteId(), open.id(), open.startedAt(), endedAt, note);
    }

    /** "I couldn't clock in": a whole shift the worker says they worked. */
    @Transactional
    public Correction missedShift(UUID workerId, UUID siteId, Instant startedAt, Instant endedAt, String note) {
        // Lock the worker and make sure the site is their employer's
        Worker worker = directory.lockWorker(workerId);
        Site site = directory.site(siteId, worker.employerId());
        // The times must make sense
        checkTimes(startedAt, endedAt);
        // Too long ago to fix in the app
        if (startedAt.isBefore(clock.instant().minus(HOW_FAR_BACK))) {
            throw ApiException.unprocessable("too_old", "Only the last 31 days can be fixed here. Speak to your manager.");
        }
        // That month's payroll must still be open, and the time can't overlap a recorded shift
        checkMonthOpen(worker.employerId(), Times.period(endedAt));
        checkNoOverlap(workerId, startedAt, endedAt);
        // Don't ask twice about the same time
        Long asked = jdbc.queryForObject("""
                select count(*) from time_correction where worker_id = ? and status = 'PENDING'
                and kind = 'MISSED_SHIFT' and started_at < ? and ended_at > ?""", Long.class,
                workerId, Times.db(endedAt), Times.db(startedAt));
        if (asked != null && asked > 0) {
            throw ApiException.conflict("already_asked", "You've already asked about this time. Your manager will see it.");
        }
        // Save the request for the manager
        return insert(worker, "MISSED_SHIFT", site.id(), null, startedAt, endedAt, note);
    }

    // The manager approves a time fix: the shift is closed (or created) and paid, like a normal clock-out
    @Transactional
    public Correction approve(UUID employerId, UUID correctionId, String note) {
        // Lock the fix (it must still be waiting), the worker and the site
        Correction c = lockPending(employerId, correctionId);
        Worker worker = directory.lockWorker(c.workerId());
        Site site = directory.site(c.siteId(), employerId);
        // That month's payroll must still be open
        checkMonthOpen(employerId, Times.period(c.endedAt()));

        ClockResult result;
        // Forgot to clock out: close the shift they're still clocked in to, at the time they gave
        if (c.kind().equals("FORGOT_OUT")) {
            OpenSession open = clockService.openSession(worker.id());
            if (open == null || !open.id().equals(c.sessionId())) {
                throw ApiException.conflict("already_out", "This worker has already clocked out.");
            }
            result = clockService.finish(worker, site, open, c.endedAt(), null, c.id(), 0);
        // Missed shift: check again that it doesn't overlap, then create the whole shift and pay it
        } else {
            checkNoOverlap(worker.id(), c.startedAt(), c.endedAt());
            result = clockService.finish(worker, site, new OpenSession(null, site.id(), c.startedAt(), null),
                    c.endedAt(), null, c.id(), 0);
        }
        // Mark the fix approved and link it to the shift
        jdbc.update("""
                update time_correction set status = 'APPROVED', decided_at = ?, decision_note = ?, session_id = ?
                where id = ?""", Times.db(clock.instant()), blankToNull(note), result.sessionId(), c.id());
        return find(c.id());
    }

    // The manager turns down a time fix
    @Transactional
    public Correction reject(UUID employerId, UUID correctionId, String reason) {
        // A reason is required
        if (reason == null || reason.isBlank()) {
            throw ApiException.badRequest("reason_required", "Tell the worker why, so they can sort it out.");
        }
        // Lock the fix (it must still be waiting) and mark it rejected
        Correction c = lockPending(employerId, correctionId);
        jdbc.update("update time_correction set status = 'REJECTED', decided_at = ?, decision_note = ? where id = ?",
                Times.db(clock.instant()), reason.trim(), c.id());
        return find(c.id());
    }

    /** Waiting ones first, then the most recent decisions. */
    public List<Correction> forEmployer(UUID employerId) {
        return jdbc.query(SELECT + """
                 where c.employer_id = ? and (c.status = 'PENDING' or c.decided_at > ?)
                order by c.status <> 'PENDING', c.created_at desc limit 40""", ROW,
                employerId, Times.db(clock.instant().minus(HOW_FAR_BACK)));
    }

    // A worker's 20 most recent time fixes
    public List<Correction> forWorker(UUID workerId) {
        return jdbc.query(SELECT + " where c.worker_id = ? order by c.created_at desc limit 20", ROW, workerId);
    }

    // Load one time fix (or answer 404 Not Found)
    public Correction find(UUID id) {
        return jdbc.query(SELECT + " where c.id = ?", ROW, id).stream().findFirst()
                .orElseThrow(() -> ApiException.notFound("Time fix"));
    }

    // Save a new time fix request
    private Correction insert(Worker worker, String kind, UUID siteId, UUID sessionId, Instant start, Instant end,
                              String note) {
        // The worker must say what happened
        if (note == null || note.isBlank()) {
            throw ApiException.badRequest("note_required", "Say what happened, so your manager can check it.");
        }
        // Save it as PENDING (the database's default status)
        UUID id = jdbc.queryForObject("""
                insert into time_correction(employer_id, worker_id, kind, site_id, session_id, started_at, ended_at,
                                            pay_period, note, created_at)
                values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?) returning id""", UUID.class,
                worker.employerId(), worker.id(), kind, siteId, sessionId, Times.db(start), Times.db(end),
                Times.period(end).toString(), note.trim(), Times.db(clock.instant()));
        return find(id);
    }

    // Lock a time fix of this employer and check it's still waiting for a decision
    private Correction lockPending(UUID employerId, UUID id) {
        var status = jdbc.queryForList("select status from time_correction where id = ? and employer_id = ? for update",
                String.class, id, employerId).stream().findFirst().orElseThrow(() -> ApiException.notFound("Time fix"));
        if (!status.equals("PENDING")) {
            throw ApiException.conflict("already_decided", "This one is already " + status.toLowerCase() + ".");
        }
        return find(id);
    }

    // Shared checks on the times a worker gives
    private void checkTimes(Instant start, Instant end) {
        // The end must be after the start
        if (end == null || start == null || !end.isAfter(start)) {
            throw ApiException.unprocessable("bad_times", "The end time must be after the start time.");
        }
        // The end can't be in the future (1 minute of leeway for slow clocks)
        if (end.isAfter(clock.instant().plus(Duration.ofMinutes(1)))) {
            throw ApiException.unprocessable("in_future", "That time hasn't happened yet.");
        }
        // At most 16 hours
        if (Duration.between(start, end).compareTo(ClockService.MAX_SHIFT) > 0) {
            throw ApiException.unprocessable("too_long", "A shift can't be longer than 16 hours.");
        }
    }

    // Once a month's payroll is locked, nothing more can be added to it
    private void checkMonthOpen(UUID employerId, YearMonth period) {
        Long locked = jdbc.queryForObject("select count(*) from payroll_run where employer_id = ? and pay_period = ?",
                Long.class, employerId, period.toString());
        if (locked != null && locked > 0) {
            throw ApiException.unprocessable("month_closed",
                    "Payroll for " + period + " is already closed, so this can't be added to it.");
        }
    }

    // The time can't overlap a shift that's already recorded (a shift still running counts up to now)
    private void checkNoOverlap(UUID workerId, Instant start, Instant end) {
        Long overlaps = jdbc.queryForObject("""
                select count(*) from work_session where worker_id = ?
                and started_at < ? and coalesce(ended_at, ?) > ?""", Long.class,
                workerId, Times.db(end), Times.db(clock.instant()), Times.db(start));
        if (overlaps != null && overlaps > 0) {
            throw ApiException.unprocessable("overlap", "This overlaps time that's already recorded.");
        }
    }

    // An empty note is stored as nothing
    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }
}
