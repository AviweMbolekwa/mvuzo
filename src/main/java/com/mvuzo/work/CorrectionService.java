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
@Service
public class CorrectionService {

    public record Correction(UUID id, UUID workerId, String workerName, String kind, UUID siteId, String siteName,
                             UUID sessionId, Instant startedAt, Instant endedAt, long minutes, String note,
                             String status, String decisionNote, Instant createdAt, Instant decidedAt) {}

    static final Duration HOW_FAR_BACK = Duration.ofDays(31);

    private static final String SELECT = """
            select c.*, w.full_name, s.name as site_name from time_correction c
            join worker w on w.id = c.worker_id join site s on s.id = c.site_id""";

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
        Worker worker = directory.lockWorker(workerId);
        OpenSession open = clockService.openSession(workerId);
        if (open == null) {
            throw ApiException.conflict("not_clocked_in", "You're not clocked in, so there's no clock-out to fix.");
        }
        checkTimes(open.startedAt(), endedAt);
        checkMonthOpen(worker.employerId(), Times.period(endedAt));
        Long asked = jdbc.queryForObject(
                "select count(*) from time_correction where session_id = ? and status = 'PENDING'", Long.class, open.id());
        if (asked != null && asked > 0) {
            throw ApiException.conflict("already_asked", "You've already asked about this shift. Your manager will see it.");
        }
        return insert(worker, "FORGOT_OUT", open.siteId(), open.id(), open.startedAt(), endedAt, note);
    }

    /** "I couldn't clock in": a whole shift the worker says they worked. */
    @Transactional
    public Correction missedShift(UUID workerId, UUID siteId, Instant startedAt, Instant endedAt, String note) {
        Worker worker = directory.lockWorker(workerId);
        Site site = directory.site(siteId, worker.employerId());
        checkTimes(startedAt, endedAt);
        if (startedAt.isBefore(clock.instant().minus(HOW_FAR_BACK))) {
            throw ApiException.unprocessable("too_old", "Only the last 31 days can be fixed here. Speak to your manager.");
        }
        checkMonthOpen(worker.employerId(), Times.period(endedAt));
        checkNoOverlap(workerId, startedAt, endedAt);
        Long asked = jdbc.queryForObject("""
                select count(*) from time_correction where worker_id = ? and status = 'PENDING'
                and kind = 'MISSED_SHIFT' and started_at < ? and ended_at > ?""", Long.class,
                workerId, Times.db(endedAt), Times.db(startedAt));
        if (asked != null && asked > 0) {
            throw ApiException.conflict("already_asked", "You've already asked about this time. Your manager will see it.");
        }
        return insert(worker, "MISSED_SHIFT", site.id(), null, startedAt, endedAt, note);
    }

    @Transactional
    public Correction approve(UUID employerId, UUID correctionId, String note) {
        Correction c = lockPending(employerId, correctionId);
        Worker worker = directory.lockWorker(c.workerId());
        Site site = directory.site(c.siteId(), employerId);
        checkMonthOpen(employerId, Times.period(c.endedAt()));

        ClockResult result;
        if (c.kind().equals("FORGOT_OUT")) {
            OpenSession open = clockService.openSession(worker.id());
            if (open == null || !open.id().equals(c.sessionId())) {
                throw ApiException.conflict("already_out", "This worker has already clocked out.");
            }
            result = clockService.finish(worker, site, open, c.endedAt(), null, c.id(), 0);
        } else {
            checkNoOverlap(worker.id(), c.startedAt(), c.endedAt());
            result = clockService.finish(worker, site, new OpenSession(null, site.id(), c.startedAt(), null),
                    c.endedAt(), null, c.id(), 0);
        }
        jdbc.update("""
                update time_correction set status = 'APPROVED', decided_at = ?, decision_note = ?, session_id = ?
                where id = ?""", Times.db(clock.instant()), blankToNull(note), result.sessionId(), c.id());
        return find(c.id());
    }

    @Transactional
    public Correction reject(UUID employerId, UUID correctionId, String reason) {
        if (reason == null || reason.isBlank()) {
            throw ApiException.badRequest("reason_required", "Tell the worker why, so they can sort it out.");
        }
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

    public List<Correction> forWorker(UUID workerId) {
        return jdbc.query(SELECT + " where c.worker_id = ? order by c.created_at desc limit 20", ROW, workerId);
    }

    public Correction find(UUID id) {
        return jdbc.query(SELECT + " where c.id = ?", ROW, id).stream().findFirst()
                .orElseThrow(() -> ApiException.notFound("Time fix"));
    }

    private Correction insert(Worker worker, String kind, UUID siteId, UUID sessionId, Instant start, Instant end,
                              String note) {
        if (note == null || note.isBlank()) {
            throw ApiException.badRequest("note_required", "Say what happened, so your manager can check it.");
        }
        UUID id = jdbc.queryForObject("""
                insert into time_correction(employer_id, worker_id, kind, site_id, session_id, started_at, ended_at,
                                            pay_period, note, created_at)
                values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?) returning id""", UUID.class,
                worker.employerId(), worker.id(), kind, siteId, sessionId, Times.db(start), Times.db(end),
                Times.period(end).toString(), note.trim(), Times.db(clock.instant()));
        return find(id);
    }

    private Correction lockPending(UUID employerId, UUID id) {
        var status = jdbc.queryForList("select status from time_correction where id = ? and employer_id = ? for update",
                String.class, id, employerId).stream().findFirst().orElseThrow(() -> ApiException.notFound("Time fix"));
        if (!status.equals("PENDING")) {
            throw ApiException.conflict("already_decided", "This one is already " + status.toLowerCase() + ".");
        }
        return find(id);
    }

    private void checkTimes(Instant start, Instant end) {
        if (end == null || start == null || !end.isAfter(start)) {
            throw ApiException.unprocessable("bad_times", "The end time must be after the start time.");
        }
        if (end.isAfter(clock.instant().plus(Duration.ofMinutes(1)))) {
            throw ApiException.unprocessable("in_future", "That time hasn't happened yet.");
        }
        if (Duration.between(start, end).compareTo(ClockService.MAX_SHIFT) > 0) {
            throw ApiException.unprocessable("too_long", "A shift can't be longer than 16 hours.");
        }
    }

    private void checkMonthOpen(UUID employerId, YearMonth period) {
        Long locked = jdbc.queryForObject("select count(*) from payroll_run where employer_id = ? and pay_period = ?",
                Long.class, employerId, period.toString());
        if (locked != null && locked > 0) {
            throw ApiException.unprocessable("month_closed",
                    "Payroll for " + period + " is already closed, so this can't be added to it.");
        }
    }

    private void checkNoOverlap(UUID workerId, Instant start, Instant end) {
        Long overlaps = jdbc.queryForObject("""
                select count(*) from work_session where worker_id = ?
                and started_at < ? and coalesce(ended_at, ?) > ?""", Long.class,
                workerId, Times.db(end), Times.db(clock.instant()), Times.db(start));
        if (overlaps != null && overlaps > 0) {
            throw ApiException.unprocessable("overlap", "This overlaps time that's already recorded.");
        }
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }
}
