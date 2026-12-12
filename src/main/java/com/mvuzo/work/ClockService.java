package com.mvuzo.work;

import com.mvuzo.common.ApiException;
import com.mvuzo.common.Times;
import com.mvuzo.employer.Directory;
import com.mvuzo.employer.Directory.Site;
import com.mvuzo.employer.Directory.Worker;
import com.mvuzo.pay.Earnings;
import com.mvuzo.pay.PayCalculator.SessionPay;
import com.mvuzo.payout.PayoutService;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.YearMonth;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Verified clock-in and clock-out. A clock-out closes the shift, works out the pay and posts it
 * to the ledger in the same transaction.
 */
// Words used here: a "clock event" is one tap on Clock in or Clock out (kept even when refused);
// a "work session" is one shift, from an accepted clock-in to its clock-out
@Service
public class ClockService {
    // A GPS reading less precise than 100 m isn't trusted
    static final double MAX_GPS_ACCURACY_M = 100;
    // No shift may be longer than 16 hours
    static final Duration MAX_SHIFT = Duration.ofHours(16);

    // What the phone sends: which site, where the phone is (latitude, longitude, how precise), and a selfie
    public record ClockRequest(
            @NotNull UUID siteId,
            @NotNull @DecimalMin("-90") @DecimalMax("90") Double lat,
            @NotNull @DecimalMin("-180") @DecimalMax("180") Double lng,
            @NotNull @PositiveOrZero Double accuracyM,
            @NotBlank String selfie) {}

    // The answer: accepted or not (and why), how far from the site, the pay for the shift on clock-out,
    // and, for an open shift, the bonus and the instant payout
    public record ClockResult(boolean accepted, String reason, UUID eventId, UUID sessionId,
                              double distanceM, SessionPay pay, UUID openShiftId, SessionPay bonus,
                              UUID instantPayoutId) {

        // A shortcut for a refused clock-in or clock-out
        static ClockResult rejected(String reason, UUID eventId, UUID sessionId, double distance) {
            return new ClockResult(false, reason, eventId, sessionId, distance, null, null, null, null);
        }
    }

    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final Directory directory;
    private final Earnings earnings;
    private final SelfieStore selfies;
    private final OpenShiftService openShifts;
    private final PayoutService payouts;

    public ClockService(JdbcTemplate jdbc, Clock clock, Directory directory, Earnings earnings, SelfieStore selfies,
                        OpenShiftService openShifts, PayoutService payouts) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.directory = directory;
        this.earnings = earnings;
        this.selfies = selfies;
        this.openShifts = openShifts;
        this.payouts = payouts;
    }

    // Clock in now
    @Transactional
    public ClockResult clockIn(UUID workerId, ClockRequest req) {
        return clockIn(workerId, req, clock.instant());
    }

    // Clock out now
    @Transactional
    public ClockResult clockOut(UUID workerId, ClockRequest req) {
        return clockOut(workerId, req, clock.instant());
    }

    /** Also used by the demo seeder to replay past shifts through the same rules. */
    @Transactional
    public ClockResult clockIn(UUID workerId, ClockRequest req, Instant at) {
        // Lock the worker so two taps can't run at the same time, and load the site
        Worker worker = directory.lockWorker(workerId);
        Site site = directory.site(req.siteId(), worker.employerId());
        // Already on a shift: can't clock in twice
        if (openSession(workerId) != null) {
            throw ApiException.conflict("already_clocked_in", "You are already clocked in. Clock out first.");
        }
        // Check the photo, and work out how far the phone is from the site
        SelfieStore.Selfie selfie = selfies.parse(req.selfie());
        double distance = Geo.distanceMeters(site.lat(), site.lng(), req.lat(), req.lng());
        // Run the checks: null means everything is fine, otherwise it's the reason for refusing
        String reason = verify(worker, site, req, distance, selfie);
        // Record the attempt either way, so the manager can see refused ones too
        UUID eventId = recordEvent(worker, site, "IN", at, req, distance, selfie, reason);
        if (reason != null) {
            // Refused: tell the worker why
            return ClockResult.rejected(reason, eventId, null, distance);
        }
        // Accepted: keep the photo (unless switched off)
        selfies.save(selfie);
        // Is this the start of an open shift the worker claimed?
        UUID openShiftId = openShifts.claimableAt(workerId, site.id(), at);
        // Start the shift
        UUID sessionId = jdbc.queryForObject("""
                insert into work_session(worker_id, site_id, clock_in_id, started_at, open_shift_id)
                values (?, ?, ?, ?, ?) returning id""", UUID.class, workerId, site.id(), eventId, Times.db(at), openShiftId);
        // Link the open shift to this shift
        if (openShiftId != null) {
            jdbc.update("update open_shift set session_id = ? where id = ?", sessionId, openShiftId);
        }
        return new ClockResult(true, null, eventId, sessionId, distance, null, openShiftId, null, null);
    }

    @Transactional
    public ClockResult clockOut(UUID workerId, ClockRequest req, Instant at) {
        // Lock the worker and find their current shift
        Worker worker = directory.lockWorker(workerId);
        OpenSession open = openSession(workerId);
        // Not on a shift: nothing to clock out of
        if (open == null) {
            throw ApiException.conflict("not_clocked_in", "You are not clocked in.");
        }
        // Load the site, check the photo and work out the distance
        Site site = directory.site(req.siteId(), worker.employerId());
        SelfieStore.Selfie selfie = selfies.parse(req.selfie());
        double distance = Geo.distanceMeters(site.lat(), site.lng(), req.lat(), req.lng());
        // Must clock out at the same site, then the same checks as clocking in
        String reason = !site.id().equals(open.siteId())
                ? "Clock out at the site where you clocked in."
                : verify(worker, site, req, distance, selfie);
        // The times must make sense
        if (reason == null && !at.isAfter(open.startedAt())) {
            reason = "Clock-out time is before clock-in time.";
        }
        if (reason == null && Duration.between(open.startedAt(), at).compareTo(MAX_SHIFT) > 0) {
            reason = "Shift is longer than 16 hours. Ask your manager to correct it.";
        }
        // Record the attempt either way
        UUID eventId = recordEvent(worker, site, "OUT", at, req, distance, selfie, reason);
        if (reason != null) {
            // Refused: tell the worker why
            return ClockResult.rejected(reason, eventId, open.id(), distance);
        }
        // Accepted: keep the photo (unless switched off)
        selfies.save(selfie);
        // A fix the worker asked for is no longer needed once they clock out themselves
        jdbc.update("""
                update time_correction set status = 'CANCELLED', decided_at = ?, decision_note = 'Clocked out in the app'
                where session_id = ? and status = 'PENDING'""", Times.db(at), open.id());
        // Close the shift and pay it
        return finish(worker, site, open, at, eventId, null, distance);
    }

    /**
     * Ends a session and posts its pay. Used by clock-out and by an approved time correction. When
     * {@code open.id()} is null the whole session comes from a correction and is inserted already closed.
     */
    ClockResult finish(Worker worker, Site site, OpenSession open, Instant at, UUID eventId, UUID correctionId,
                       double distance) {
        // How long the shift was, which pay month it belongs to, and the pay for it
        int minutes = (int) Duration.between(open.startedAt(), at).toMinutes();
        YearMonth period = Times.period(at);
        SessionPay p = earnings.forMinutes(worker, minutes, period);

        // A shift from a time fix doesn't exist yet: create it already finished.
        // A normal shift exists: fill in its end and its pay.
        UUID sessionId = open.id();
        if (sessionId == null) {
            sessionId = jdbc.queryForObject("""
                    insert into work_session(worker_id, site_id, correction_id, started_at, ended_at, minutes,
                                             pay_period, gross, paye, uif, net)
                    values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) returning id""", UUID.class,
                    worker.id(), site.id(), correctionId, Times.db(open.startedAt()), Times.db(at), minutes,
                    period.toString(), p.gross(), p.paye(), p.uif(), p.net());
        } else {
            jdbc.update("""
                    update work_session set clock_out_id = ?, correction_id = coalesce(?, correction_id), ended_at = ?,
                           minutes = ?, pay_period = ?, gross = ?, paye = ?, uif = ?, net = ?
                    where id = ?""", eventId, correctionId, Times.db(at), minutes, period.toString(),
                    p.gross(), p.paye(), p.uif(), p.net(), sessionId);
        }
        // Record the pay in the ledger, noting when a manager fixed the time
        String how = correctionId == null ? "" : " (time fixed by manager)";
        earnings.post(worker, "SHIFT_EARNED", sessionId, worker.fullName() + ": " + minutes + " min at " + site.name() + how, p);

        // A normal shift: done
        if (open.openShiftId() == null) {
            return new ClockResult(true, null, eventId, sessionId, distance, p, null, null, null);
        }
        // A claimed open shift: add the bonus and pay all of it now
        jdbc.update("update open_shift set status = 'COMPLETED' where id = ?", open.openShiftId());
        // Pay the shift's bonus as an extra earning (if it has one)
        BigDecimal bonusGross = openShifts.bonus(open.openShiftId());
        SessionPay bonus = bonusGross.signum() > 0
                ? earnings.recordExtra(worker, "SHIFT_BONUS", open.openShiftId(), bonusGross, at,
                        worker.fullName() + " open-shift bonus")
                : null;
        // Send the shift's net pay plus the bonus's net to the worker right away
        BigDecimal instant = p.net().add(bonus == null ? BigDecimal.ZERO : bonus.net());
        UUID payoutId = payouts.createInstant(worker, instant, "BOUNTY", "bounty:" + sessionId, null,
                worker.fullName() + " open shift paid in full R" + instant);
        return new ClockResult(true, null, eventId, sessionId, distance, p, open.openShiftId(), bonus, payoutId);
    }

    // The checks for clocking in and out. Returns null when everything is fine,
    // otherwise a sentence telling the worker what went wrong.
    private String verify(Worker worker, Site site, ClockRequest req, double distance, SelfieStore.Selfie selfie) {
        // The phone's GPS reading is too rough to trust
        if (req.accuracyM() > MAX_GPS_ACCURACY_M) {
            return "GPS is not accurate enough (±%dm). Move into the open and try again."
                    .formatted(Math.round(req.accuracyM()));
        }
        // The phone is outside the site's circle
        if (distance > site.radiusM()) {
            return "You are %dm from %s. You need to be within %dm."
                    .formatted(Math.round(distance), site.name(), site.radiusM());
        }
        // The exact same photo was used before (someone sending an old selfie)
        Boolean reused = jdbc.queryForObject(
                "select exists(select 1 from clock_event where worker_id = ? and selfie_sha256 = ? and accepted)",
                Boolean.class, worker.id(), selfie.sha256());
        if (Boolean.TRUE.equals(reused)) {
            return "This selfie was already used. Take a new photo.";
        }
        return null;
    }

    // Save one clock-in or clock-out attempt, accepted or refused, with where it happened
    private UUID recordEvent(Worker worker, Site site, String kind, Instant at, ClockRequest req, double distance,
                             SelfieStore.Selfie selfie, String reason) {
        return jdbc.queryForObject("""
                insert into clock_event(worker_id, site_id, kind, occurred_at, lat, lng, accuracy_m, distance_m,
                                        selfie_sha256, accepted, reject_reason)
                values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) returning id""", UUID.class,
                worker.id(), site.id(), kind, Times.db(at), req.lat(), req.lng(), req.accuracyM(), distance,
                selfie.sha256(), reason == null, reason);
    }

    // A shift that has started but not ended
    record OpenSession(UUID id, UUID siteId, Instant startedAt, UUID openShiftId) {}

    // The worker's current shift, or null if they aren't clocked in
    OpenSession openSession(UUID workerId) {
        return jdbc.query(
                "select id, site_id, started_at, open_shift_id from work_session where worker_id = ? and ended_at is null",
                (rs, i) -> new OpenSession(rs.getObject("id", UUID.class), rs.getObject("site_id", UUID.class),
                        Times.instant(rs, "started_at"), rs.getObject("open_shift_id", UUID.class)), workerId)
                .stream().findFirst().orElse(null);
    }
}
