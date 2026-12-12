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
@Service
public class ClockService {
    static final double MAX_GPS_ACCURACY_M = 100;
    static final Duration MAX_SHIFT = Duration.ofHours(16);

    public record ClockRequest(
            @NotNull UUID siteId,
            @NotNull @DecimalMin("-90") @DecimalMax("90") Double lat,
            @NotNull @DecimalMin("-180") @DecimalMax("180") Double lng,
            @NotNull @PositiveOrZero Double accuracyM,
            @NotBlank String selfie) {}

    public record ClockResult(boolean accepted, String reason, UUID eventId, UUID sessionId,
                              double distanceM, SessionPay pay, UUID openShiftId, SessionPay bonus,
                              UUID instantPayoutId) {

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

    @Transactional
    public ClockResult clockIn(UUID workerId, ClockRequest req) {
        return clockIn(workerId, req, clock.instant());
    }

    @Transactional
    public ClockResult clockOut(UUID workerId, ClockRequest req) {
        return clockOut(workerId, req, clock.instant());
    }

    /** Also used by the demo seeder to replay past shifts through the same rules. */
    @Transactional
    public ClockResult clockIn(UUID workerId, ClockRequest req, Instant at) {
        Worker worker = directory.lockWorker(workerId);
        Site site = directory.site(req.siteId(), worker.employerId());
        if (openSession(workerId) != null) {
            throw ApiException.conflict("already_clocked_in", "You are already clocked in. Clock out first.");
        }
        SelfieStore.Selfie selfie = selfies.parse(req.selfie());
        double distance = Geo.distanceMeters(site.lat(), site.lng(), req.lat(), req.lng());
        String reason = verify(worker, site, req, distance, selfie);
        UUID eventId = recordEvent(worker, site, "IN", at, req, distance, selfie, reason);
        if (reason != null) {
            return ClockResult.rejected(reason, eventId, null, distance);
        }
        selfies.save(selfie);
        UUID openShiftId = openShifts.claimableAt(workerId, site.id(), at);
        UUID sessionId = jdbc.queryForObject("""
                insert into work_session(worker_id, site_id, clock_in_id, started_at, open_shift_id)
                values (?, ?, ?, ?, ?) returning id""", UUID.class, workerId, site.id(), eventId, Times.db(at), openShiftId);
        if (openShiftId != null) {
            jdbc.update("update open_shift set session_id = ? where id = ?", sessionId, openShiftId);
        }
        return new ClockResult(true, null, eventId, sessionId, distance, null, openShiftId, null, null);
    }

    @Transactional
    public ClockResult clockOut(UUID workerId, ClockRequest req, Instant at) {
        Worker worker = directory.lockWorker(workerId);
        OpenSession open = openSession(workerId);
        if (open == null) {
            throw ApiException.conflict("not_clocked_in", "You are not clocked in.");
        }
        Site site = directory.site(req.siteId(), worker.employerId());
        SelfieStore.Selfie selfie = selfies.parse(req.selfie());
        double distance = Geo.distanceMeters(site.lat(), site.lng(), req.lat(), req.lng());
        String reason = !site.id().equals(open.siteId())
                ? "Clock out at the site where you clocked in."
                : verify(worker, site, req, distance, selfie);
        if (reason == null && !at.isAfter(open.startedAt())) {
            reason = "Clock-out time is before clock-in time.";
        }
        if (reason == null && Duration.between(open.startedAt(), at).compareTo(MAX_SHIFT) > 0) {
            reason = "Shift is longer than 16 hours. Ask your manager to correct it.";
        }
        UUID eventId = recordEvent(worker, site, "OUT", at, req, distance, selfie, reason);
        if (reason != null) {
            return ClockResult.rejected(reason, eventId, open.id(), distance);
        }
        selfies.save(selfie);
        // A fix the worker asked for is no longer needed once they clock out themselves
        jdbc.update("""
                update time_correction set status = 'CANCELLED', decided_at = ?, decision_note = 'Clocked out in the app'
                where session_id = ? and status = 'PENDING'""", Times.db(at), open.id());
        return finish(worker, site, open, at, eventId, null, distance);
    }

    /**
     * Ends a session and posts its pay. Used by clock-out and by an approved time correction. When
     * {@code open.id()} is null the whole session comes from a correction and is inserted already closed.
     */
    ClockResult finish(Worker worker, Site site, OpenSession open, Instant at, UUID eventId, UUID correctionId,
                       double distance) {
        int minutes = (int) Duration.between(open.startedAt(), at).toMinutes();
        YearMonth period = Times.period(at);
        SessionPay p = earnings.forMinutes(worker, minutes, period);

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
        String how = correctionId == null ? "" : " (time fixed by manager)";
        earnings.post(worker, "SHIFT_EARNED", sessionId, worker.fullName() + ": " + minutes + " min at " + site.name() + how, p);

        if (open.openShiftId() == null) {
            return new ClockResult(true, null, eventId, sessionId, distance, p, null, null, null);
        }
        // A claimed open shift: add the bonus and pay all of it now
        jdbc.update("update open_shift set status = 'COMPLETED' where id = ?", open.openShiftId());
        BigDecimal bonusGross = openShifts.bonus(open.openShiftId());
        SessionPay bonus = bonusGross.signum() > 0
                ? earnings.recordExtra(worker, "SHIFT_BONUS", open.openShiftId(), bonusGross, at,
                        worker.fullName() + " open-shift bonus")
                : null;
        BigDecimal instant = p.net().add(bonus == null ? BigDecimal.ZERO : bonus.net());
        UUID payoutId = payouts.createInstant(worker, instant, "BOUNTY", "bounty:" + sessionId, null,
                worker.fullName() + " open shift paid in full R" + instant);
        return new ClockResult(true, null, eventId, sessionId, distance, p, open.openShiftId(), bonus, payoutId);
    }

    private String verify(Worker worker, Site site, ClockRequest req, double distance, SelfieStore.Selfie selfie) {
        if (req.accuracyM() > MAX_GPS_ACCURACY_M) {
            return "GPS is not accurate enough (±%dm). Move into the open and try again."
                    .formatted(Math.round(req.accuracyM()));
        }
        if (distance > site.radiusM()) {
            return "You are %dm from %s. You need to be within %dm."
                    .formatted(Math.round(distance), site.name(), site.radiusM());
        }
        Boolean reused = jdbc.queryForObject(
                "select exists(select 1 from clock_event where worker_id = ? and selfie_sha256 = ? and accepted)",
                Boolean.class, worker.id(), selfie.sha256());
        if (Boolean.TRUE.equals(reused)) {
            return "This selfie was already used. Take a new photo.";
        }
        return null;
    }

    private UUID recordEvent(Worker worker, Site site, String kind, Instant at, ClockRequest req, double distance,
                             SelfieStore.Selfie selfie, String reason) {
        return jdbc.queryForObject("""
                insert into clock_event(worker_id, site_id, kind, occurred_at, lat, lng, accuracy_m, distance_m,
                                        selfie_sha256, accepted, reject_reason)
                values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) returning id""", UUID.class,
                worker.id(), site.id(), kind, Times.db(at), req.lat(), req.lng(), req.accuracyM(), distance,
                selfie.sha256(), reason == null, reason);
    }

    record OpenSession(UUID id, UUID siteId, Instant startedAt, UUID openShiftId) {}

    OpenSession openSession(UUID workerId) {
        return jdbc.query(
                "select id, site_id, started_at, open_shift_id from work_session where worker_id = ? and ended_at is null",
                (rs, i) -> new OpenSession(rs.getObject("id", UUID.class), rs.getObject("site_id", UUID.class),
                        Times.instant(rs, "started_at"), rs.getObject("open_shift_id", UUID.class)), workerId)
                .stream().findFirst().orElse(null);
    }
}
