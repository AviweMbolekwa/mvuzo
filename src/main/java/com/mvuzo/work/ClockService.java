package com.mvuzo.work;

import static com.mvuzo.ledger.Ledger.credit;
import static com.mvuzo.ledger.Ledger.debit;

import com.mvuzo.common.ApiException;
import com.mvuzo.common.Money;
import com.mvuzo.common.Times;
import com.mvuzo.employer.Directory;
import com.mvuzo.employer.Directory.Site;
import com.mvuzo.employer.Directory.Worker;
import com.mvuzo.ledger.Ledger;
import com.mvuzo.ledger.Ledger.Kind;
import com.mvuzo.pay.PayCalculator;
import com.mvuzo.pay.PayCalculator.SessionPay;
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
import java.util.List;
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
                              double distanceM, SessionPay pay) {}

    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final Directory directory;
    private final PayCalculator pay;
    private final Ledger ledger;
    private final SelfieStore selfies;

    public ClockService(JdbcTemplate jdbc, Clock clock, Directory directory, PayCalculator pay, Ledger ledger,
                        SelfieStore selfies) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.directory = directory;
        this.pay = pay;
        this.ledger = ledger;
        this.selfies = selfies;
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
            return new ClockResult(false, reason, eventId, null, distance, null);
        }
        selfies.save(selfie);
        UUID sessionId = jdbc.queryForObject("""
                insert into work_session(worker_id, site_id, clock_in_id, started_at)
                values (?, ?, ?, ?) returning id""", UUID.class, workerId, site.id(), eventId, Times.db(at));
        return new ClockResult(true, null, eventId, sessionId, distance, null);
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
            return new ClockResult(false, reason, eventId, open.id(), distance, null);
        }
        selfies.save(selfie);

        int minutes = (int) Duration.between(open.startedAt(), at).toMinutes();
        YearMonth period = Times.period(at);
        BigDecimal uifSoFar = Money.orZero(jdbc.queryForObject(
                "select sum(uif) from work_session where worker_id = ? and pay_period = ?",
                BigDecimal.class, workerId, period.toString()));
        BigDecimal rate = pay.effectivePayeRate(worker.hourlyRate(), worker.expectedMonthlyHours(),
                worker.dateOfBirth());
        SessionPay p = pay.forSession(worker.hourlyRate(), minutes, rate, uifSoFar);

        jdbc.update("""
                update work_session set clock_out_id = ?, ended_at = ?, minutes = ?, pay_period = ?,
                       gross = ?, paye = ?, uif = ?, net = ?
                where id = ?""", eventId, Times.db(at), minutes, period.toString(),
                p.gross(), p.paye(), p.uif(), p.net(), open.id());

        if (p.gross().signum() > 0) {
            UUID emp = worker.employerId();
            ledger.post("SHIFT_EARNED", open.id(),
                    worker.fullName() + ": " + minutes + " min at " + site.name(),
                    List.of(
                            debit(Ledger.wagesExpense(emp), Kind.EXPENSE, p.gross()),
                            credit(Ledger.wagesPayable(worker.id()), Kind.LIABILITY, p.net()),
                            credit(Ledger.payePayable(emp), Kind.LIABILITY, p.paye()),
                            credit(Ledger.uifPayable(emp), Kind.LIABILITY, p.uif()),
                            // Employer's matching UIF contribution
                            debit(Ledger.uifExpense(emp), Kind.EXPENSE, p.uif()),
                            credit(Ledger.uifPayable(emp), Kind.LIABILITY, p.uif())));
        }
        return new ClockResult(true, null, eventId, open.id(), distance, p);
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

    record OpenSession(UUID id, UUID siteId, Instant startedAt) {}

    OpenSession openSession(UUID workerId) {
        return jdbc.query("select id, site_id, started_at from work_session where worker_id = ? and ended_at is null",
                (rs, i) -> new OpenSession(rs.getObject("id", UUID.class), rs.getObject("site_id", UUID.class),
                        Times.instant(rs, "started_at")), workerId).stream().findFirst().orElse(null);
    }
}
