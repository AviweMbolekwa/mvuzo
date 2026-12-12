package com.mvuzo.payout;

import static com.mvuzo.ledger.Ledger.credit;
import static com.mvuzo.ledger.Ledger.debit;

import com.mvuzo.common.ApiException;
import com.mvuzo.common.Money;
import com.mvuzo.common.Times;
import com.mvuzo.employer.Directory;
import com.mvuzo.employer.Directory.Employer;
import com.mvuzo.employer.Directory.Worker;
import com.mvuzo.ledger.Ledger;
import com.mvuzo.ledger.Ledger.Kind;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Early access to wages already earned this month. A worker can take up to the employer's limit
 * (for example 50%) of their net pay so far, less what they have already taken.
 */
@Service
public class PayoutService {
    private static final Logger log = LoggerFactory.getLogger(PayoutService.class);

    public record Balance(String period, BigDecimal earnedGross, BigDecimal earnedNet, BigDecimal limitPct,
                          BigDecimal advanceLimit, BigDecimal alreadyTaken, BigDecimal available,
                          BigDecimal fee, BigDecimal minPayout) {}

    public record Payout(UUID id, UUID workerId, String period, BigDecimal amount, BigDecimal fee, String status,
                         String providerRef, String failureReason, Instant createdAt, Instant settledAt) {}

    public record RequestResult(Payout payout, boolean replayed) {}

    public enum UpdateOutcome { APPLIED, DUPLICATE }

    private static final RowMapper<Payout> PAYOUT = (rs, i) -> new Payout(
            rs.getObject("id", UUID.class), rs.getObject("worker_id", UUID.class), rs.getString("pay_period"),
            Money.round(rs.getBigDecimal("amount")), Money.round(rs.getBigDecimal("fee")), rs.getString("status"),
            rs.getString("provider_ref"), rs.getString("failure_reason"), Times.instant(rs, "created_at"),
            Times.instant(rs, "settled_at"));

    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final Directory directory;
    private final Ledger ledger;
    private final PayoutProvider provider;
    private final TransactionTemplate tx;

    public PayoutService(JdbcTemplate jdbc, Clock clock, Directory directory, Ledger ledger, PayoutProvider provider,
                         TransactionTemplate tx) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.clock = clock;
        this.directory = directory;
        this.ledger = ledger;
        this.provider = provider;
    }

    public Balance balance(UUID workerId) {
        Worker worker = directory.worker(workerId);
        return balance(worker, directory.employer(worker.employerId()), Times.period(clock.instant()));
    }

    Balance balance(Worker worker, Employer employer, YearMonth period) {
        String p = period.toString();
        BigDecimal[] earned = jdbc.queryForObject(
                "select coalesce(sum(gross), 0), coalesce(sum(net), 0) from work_session where worker_id = ? and pay_period = ?",
                (rs, i) -> new BigDecimal[] {rs.getBigDecimal(1), rs.getBigDecimal(2)}, worker.id(), p);
        BigDecimal taken = Money.orZero(jdbc.queryForObject("""
                select sum(amount + fee) from payout
                where worker_id = ? and pay_period = ? and status in ('PENDING', 'SETTLED')""",
                BigDecimal.class, worker.id(), p));
        BigDecimal net = Money.round(earned[1]);
        BigDecimal limit = Money.floor(net.multiply(employer.advanceLimitPct()));
        BigDecimal available = limit.subtract(taken).max(BigDecimal.ZERO);
        return new Balance(p, Money.round(earned[0]), net, employer.advanceLimitPct(), limit, taken,
                Money.round(available), employer.payoutFee(), employer.minPayout());
    }

    /**
     * Reserves the money and posts it to the ledger. Sending the same Idempotency-Key again returns
     * the first payout instead of paying twice.
     */
    @Transactional
    public RequestResult request(UUID workerId, BigDecimal amount, String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank() || idempotencyKey.length() > 100) {
            throw ApiException.badRequest("idempotency_key_required",
                    "Send a unique Idempotency-Key header (up to 100 characters) with each payout request");
        }
        if (amount == null || amount.signum() <= 0 || amount.scale() > 2) {
            throw ApiException.badRequest("invalid_amount", "Amount must be a positive rand amount with at most 2 decimals");
        }
        Worker worker = directory.lockWorker(workerId); // one request per worker at a time
        Payout existing = jdbc.query("select * from payout where worker_id = ? and idempotency_key = ?",
                PAYOUT, workerId, idempotencyKey).stream().findFirst().orElse(null);
        if (existing != null) {
            if (existing.amount().compareTo(amount) != 0) {
                throw ApiException.conflict("idempotency_key_reused",
                        "This Idempotency-Key was already used for a different amount");
            }
            return new RequestResult(existing, true);
        }

        Employer employer = directory.employer(worker.employerId());
        YearMonth period = Times.period(clock.instant());
        assertPeriodOpen(employer.id(), period);
        Balance balance = balance(worker, employer, period);
        BigDecimal value = Money.round(amount);
        if (value.compareTo(employer.minPayout()) < 0) {
            throw ApiException.unprocessable("below_minimum", "The smallest payout is R" + employer.minPayout());
        }
        BigDecimal total = value.add(employer.payoutFee());
        if (total.compareTo(balance.available()) > 0) {
            throw ApiException.unprocessable("insufficient_earned_wages",
                    "You can take up to R%s right now (fee R%s included)".formatted(
                            balance.available().subtract(employer.payoutFee()).max(BigDecimal.ZERO),
                            employer.payoutFee()));
        }

        UUID id = jdbc.queryForObject("""
                insert into payout(worker_id, idempotency_key, pay_period, amount, fee, status, created_at)
                values (?, ?, ?, ?, ?, 'PENDING', ?) returning id""", UUID.class,
                workerId, idempotencyKey, period.toString(), value, employer.payoutFee(), Times.db(clock.instant()));
        ledger.post("PAYOUT_REQUESTED", id, worker.fullName() + " early payout R" + value, List.of(
                debit(Ledger.wagesPayable(workerId), Kind.LIABILITY, total),
                credit(Ledger.payoutClearing(employer.id()), Kind.LIABILITY, value),
                credit(Ledger.feeIncome(employer.id()), Kind.INCOME, employer.payoutFee())));
        return new RequestResult(find(id), false);
    }

    /**
     * Hands a committed payout to the provider. The claim update makes sure only one caller sends it.
     */
    public Payout dispatch(UUID payoutId) {
        int claimed = jdbc.update(
                "update payout set provider_ref = 'claimed:' || id where id = ? and provider_ref is null and status = 'PENDING'",
                payoutId);
        if (claimed == 0) {
            return find(payoutId);
        }
        Payout p = find(payoutId);
        Worker worker = directory.worker(p.workerId());
        try {
            String ref = provider.send(new PayoutProvider.Instruction(p.id(), p.amount(), worker.fullName(),
                    worker.bankName(), worker.accountLast4(), "MVUZO " + p.period()));
            jdbc.update("update payout set provider_ref = ? where id = ?", ref, payoutId);
        } catch (RuntimeException e) {
            log.warn("Provider rejected payout {}: {}", payoutId, e.getMessage());
            fail(payoutId, "Provider error: " + e.getMessage());
        }
        return find(payoutId);
    }

    /** Applies a provider webhook. Safe to receive the same event more than once. */
    @Transactional
    public UpdateOutcome applyProviderUpdate(String providerRef, String status, String reason) {
        Payout p = jdbc.query("select * from payout where provider_ref = ? for update", PAYOUT, providerRef)
                .stream().findFirst().orElseThrow(() -> ApiException.notFound("Payout"));
        if (p.status().equals(status)) {
            return UpdateOutcome.DUPLICATE;
        }
        if (!p.status().equals("PENDING")) {
            throw ApiException.conflict("payout_already_final", "Payout is already " + p.status());
        }
        if (status.equals("SETTLED")) {
            Worker worker = directory.worker(p.workerId());
            jdbc.update("update payout set status = 'SETTLED', settled_at = ? where id = ?",
                    Times.db(clock.instant()), p.id());
            ledger.post("PAYOUT_SETTLED", p.id(), "Paid to " + worker.fullName() + " " + worker.bankName()
                    + " ****" + worker.accountLast4(), List.of(
                    debit(Ledger.payoutClearing(worker.employerId()), Kind.LIABILITY, p.amount()),
                    credit(Ledger.employerBank(worker.employerId()), Kind.ASSET, p.amount())));
        } else {
            reverse(p, reason == null ? "Failed at provider" : reason);
        }
        return UpdateOutcome.APPLIED;
    }

    /** Runs in its own transaction: it is called from dispatch, outside any transaction. */
    public void fail(UUID payoutId, String reason) {
        tx.executeWithoutResult(status -> {
            Payout p = jdbc.query("select * from payout where id = ? for update", PAYOUT, payoutId).get(0);
            if (p.status().equals("PENDING")) {
                reverse(p, reason);
            }
        });
    }

    private void reverse(Payout p, String reason) {
        jdbc.update("update payout set status = 'FAILED', failure_reason = ? where id = ?", reason, p.id());
        UUID employerId = directory.worker(p.workerId()).employerId();
        List<Ledger.Leg> legs = new ArrayList<>();
        legs.add(debit(Ledger.payoutClearing(employerId), Kind.LIABILITY, p.amount()));
        legs.add(debit(Ledger.feeIncome(employerId), Kind.INCOME, p.fee()));
        legs.add(credit(Ledger.wagesPayable(p.workerId()), Kind.LIABILITY, p.amount().add(p.fee())));
        ledger.post("PAYOUT_FAILED", p.id(), "Reversed: " + reason, legs);
    }

    private void assertPeriodOpen(UUID employerId, YearMonth period) {
        Boolean locked = jdbc.queryForObject(
                "select exists(select 1 from payroll_run where employer_id = ? and pay_period = ?)",
                Boolean.class, employerId, period.toString());
        if (Boolean.TRUE.equals(locked)) {
            throw ApiException.unprocessable("period_locked", "Payroll for " + period + " is already closed");
        }
    }

    public Payout find(UUID id) {
        return jdbc.query("select * from payout where id = ?", PAYOUT, id).stream().findFirst()
                .orElseThrow(() -> ApiException.notFound("Payout"));
    }

    public List<Payout> forWorker(UUID workerId, int limit) {
        return jdbc.query("select * from payout where worker_id = ? order by created_at desc limit ?",
                PAYOUT, workerId, limit);
    }

    public List<Payout> forEmployer(UUID employerId, int limit) {
        return jdbc.query("""
                select p.* from payout p join worker w on w.id = p.worker_id
                where w.employer_id = ? order by p.created_at desc limit ?""", PAYOUT, employerId, limit);
    }
}
