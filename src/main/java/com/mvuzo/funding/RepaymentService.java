package com.mvuzo.funding;

import static com.mvuzo.ledger.Ledger.credit;
import static com.mvuzo.ledger.Ledger.debit;

import com.mvuzo.common.ApiException;
import com.mvuzo.common.Money;
import com.mvuzo.common.Times;
import com.mvuzo.funding.FundingService.Facility;
import com.mvuzo.ledger.Ledger;
import com.mvuzo.ledger.Ledger.Kind;
import com.mvuzo.payout.PayoutProvider;
import com.mvuzo.payout.PayoutService.UpdateOutcome;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.YearMonth;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The employer paying a lender back, one month at a time: that month's early pay plus the fees.
 * It is sent when payroll is approved, or from the Funding tab if payroll is running late.
 */
// A repayment goes PENDING (sent to the bank) -> SETTLED (the lender has it) or FAILED (can be tried again)
@Service
public class RepaymentService {
    private static final Logger log = LoggerFactory.getLogger(RepaymentService.class);

    // One repayment, as the screens show it
    public record Repayment(UUID id, UUID facilityId, String period, BigDecimal amount, String status,
                            String failureReason, Instant createdAt, Instant settledAt) {}

    // Turns one row of the repayment table into a Repayment
    private static final RowMapper<Repayment> REPAYMENT = (rs, i) -> new Repayment(
            rs.getObject("id", UUID.class), rs.getObject("facility_id", UUID.class), rs.getString("pay_period"),
            Money.round(rs.getBigDecimal("amount")), rs.getString("status"), rs.getString("failure_reason"),
            Times.instant(rs, "created_at"), Times.instant(rs, "settled_at"));

    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final FundingService funding;
    private final Ledger ledger;
    private final PayoutProvider provider;
    // Always a transaction of its own: sending happens after the caller's transaction has finished
    private final TransactionTemplate own;

    public RepaymentService(JdbcTemplate jdbc, Clock clock, FundingService funding, Ledger ledger,
                            PayoutProvider provider, PlatformTransactionManager txManager) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.funding = funding;
        this.ledger = ledger;
        this.provider = provider;
        this.own = new TransactionTemplate(txManager);
        this.own.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /** Payday: pay back every lender who funded this month and hasn't been paid yet. */
    @Transactional
    public void repayMonth(UUID employerId, YearMonth period) {
        List<UUID> unpaid = jdbc.queryForList("""
                select distinct f.id from facility f join payout p on p.facility_id = f.id
                where f.employer_id = ? and p.pay_period = ? and p.status = 'SETTLED' and not exists (
                    select 1 from repayment r where r.facility_id = f.id and r.pay_period = p.pay_period
                    and r.status in ('PENDING', 'SETTLED'))""", UUID.class, employerId, period.toString());
        for (UUID facilityId : unpaid) repay(employerId, facilityId, period);
    }

    /** Pays one lender back for one month. The amount always comes from the records, never from the request. */
    @Transactional
    public Repayment repay(UUID employerId, UUID facilityId, YearMonth period) {
        // Hold the agreement so two clicks can't repay the same month twice
        Facility f = funding.lockOf(employerId, facilityId);
        // While the month is running, workers can still take more
        if (!period.isBefore(Times.period(clock.instant()))) {
            throw ApiException.unprocessable("month_not_over", period + " has not ended yet");
        }
        // Already paid, or on its way
        Boolean live = jdbc.queryForObject("""
                select exists(select 1 from repayment where facility_id = ? and pay_period = ?
                              and status in ('PENDING', 'SETTLED'))""", Boolean.class, facilityId, period.toString());
        if (Boolean.TRUE.equals(live)) {
            throw ApiException.conflict("already_repaid", "The repayment for " + period + " was already sent");
        }
        // A payout still on its way could change the total
        Boolean sending = jdbc.queryForObject("""
                select exists(select 1 from payout where facility_id = ? and pay_period = ? and status = 'PENDING')""",
                Boolean.class, facilityId, period.toString());
        if (Boolean.TRUE.equals(sending)) {
            throw ApiException.unprocessable("payouts_pending", "An early payout from " + period + " is still being processed");
        }
        // What reached the workers that month, plus the lender's fees
        BigDecimal amount = Money.round(jdbc.queryForObject("""
                select coalesce(sum(amount + fee), 0) from payout
                where facility_id = ? and pay_period = ? and status = 'SETTLED'""",
                BigDecimal.class, facilityId, period.toString()));
        if (amount.signum() == 0) {
            throw ApiException.unprocessable("nothing_owed", "Nothing is owed to " + f.lenderName() + " for " + period);
        }
        // Save it as PENDING, and send it once that's saved
        UUID id = jdbc.queryForObject("""
                insert into repayment(facility_id, pay_period, amount, status, created_at)
                values (?, ?, ?, 'PENDING', ?) returning id""", UUID.class,
                facilityId, period.toString(), amount, Times.db(clock.instant()));
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                send(id, f, period, amount);
            }
        });
        return find(id);
    }

    // Ask the bank to move the money from the employer's account to the lender's
    private void send(UUID id, Facility f, YearMonth period, BigDecimal amount) {
        String ref = null, problem = null;
        try {
            ref = provider.repayLender(new PayoutProvider.Repayment(id, amount, f.employerId(), f.lenderId(),
                    "MVUZO REPAY " + period));
        } catch (RuntimeException e) {
            // The bank refused straight away: the month is still owed and can be tried again
            log.warn("Provider rejected repayment {}: {}", id, e.getMessage());
            problem = "Provider error: " + e.getMessage();
        }
        String providerRef = ref, reason = problem;
        own.executeWithoutResult(s -> {
            if (reason == null) jdbc.update("update repayment set provider_ref = ? where id = ?", providerRef, id);
            else jdbc.update("update repayment set status = 'FAILED', failure_reason = ? where id = ?", reason, id);
        });
    }

    // Whether a bank reference belongs to a repayment (and not to a worker's payout)
    public boolean knows(String providerRef) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "select exists(select 1 from repayment where provider_ref = ?)", Boolean.class, providerRef));
    }

    /** Applies a bank webhook. Safe to receive the same event more than once. */
    @Transactional
    public UpdateOutcome applyProviderUpdate(String providerRef, String status, String reason) {
        // Find and lock the repayment the bank is talking about
        Repayment r = jdbc.query("select * from repayment where provider_ref = ? for update", REPAYMENT, providerRef)
                .stream().findFirst().orElseThrow(() -> ApiException.notFound("Repayment"));
        if (r.status().equals(status)) return UpdateOutcome.DUPLICATE;
        if (!r.status().equals("PENDING")) {
            throw ApiException.conflict("repayment_already_final", "Repayment is already " + r.status());
        }
        if (status.equals("SETTLED")) {
            // The lender has the money: the employer's debt to them goes down, and so does the employer's bank balance
            Facility f = funding.facility(r.facilityId());
            jdbc.update("update repayment set status = 'SETTLED', settled_at = ? where id = ?",
                    Times.db(clock.instant()), r.id());
            ledger.post("LENDER_REPAID", r.id(), "Repaid " + f.lenderName() + " for " + r.period(), List.of(
                    debit(Ledger.lenderPayable(f.employerId(), f.lenderId()), Kind.LIABILITY, r.amount()),
                    credit(Ledger.employerBank(f.employerId()), Kind.ASSET, r.amount())));
        } else {
            // It didn't go through: nothing moved, so the ledger has nothing to undo
            jdbc.update("update repayment set status = 'FAILED', failure_reason = ? where id = ?",
                    reason == null ? "Failed at provider" : reason, r.id());
        }
        return UpdateOutcome.APPLIED;
    }

    // Load one repayment
    public Repayment find(UUID id) {
        return jdbc.query("select * from repayment where id = ?", REPAYMENT, id).stream().findFirst()
                .orElseThrow(() -> ApiException.notFound("Repayment"));
    }
}
