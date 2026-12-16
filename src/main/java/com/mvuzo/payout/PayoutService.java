package com.mvuzo.payout;

import static com.mvuzo.ledger.Ledger.credit;
import static com.mvuzo.ledger.Ledger.debit;

import com.mvuzo.common.ApiException;
import com.mvuzo.common.Money;
import com.mvuzo.common.Times;
import com.mvuzo.employer.Directory;
import com.mvuzo.employer.Directory.Employer;
import com.mvuzo.employer.Directory.Worker;
import com.mvuzo.funding.FundingService;
import com.mvuzo.ledger.Ledger;
import com.mvuzo.ledger.Ledger.Kind;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Money paid to workers before payday.
 * <ul>
 *   <li>ADVANCE: the worker takes up to the employer's limit (for example 50%) of net pay earned so far.
 *       Paid from the employer's account, or by a lender the employer has an agreement with.</li>
 *   <li>ESSENTIAL: airtime, data, electricity or groceries bought from the same limit, with no fee.</li>
 *   <li>BOUNTY: 100% of an open shift's pay plus its bonus, sent at clock-out.</li>
 *   <li>MILESTONE: 100% of a worker's share of a verified project milestone, paid from the project's escrow.</li>
 * </ul>
 */
// A payout's status goes PENDING (sent to the bank) -> SETTLED (arrived) or FAILED (money given back)
@Service
public class PayoutService {
    private static final Logger log = LoggerFactory.getLogger(PayoutService.class);

    // What a worker has earned this month and what they can take now.
    // advanceBase = net pay that early pay can come from; advanceLimit = the employer's share of that (such as 50%);
    // alreadyTaken = early pay so far (fees included); available = what's left to take; owedAtPayday = still to come;
    // essentialsAvailable = what's left for essentials, which the employer always pays for;
    // facilityId and funder = the lender paying for early pay (null = the employer); paused = why it's stopped, if it is
    public record Balance(String period, BigDecimal earnedGross, BigDecimal earnedNet, BigDecimal paidInstantly,
                          BigDecimal advanceBase, BigDecimal limitPct, BigDecimal advanceLimit,
                          BigDecimal alreadyTaken, BigDecimal available, BigDecimal owedAtPayday,
                          BigDecimal fee, BigDecimal minPayout, BigDecimal essentialsAvailable, UUID facilityId,
                          String funder, String paused) {}

    // One payout, as the screens show it
    public record Payout(UUID id, UUID workerId, String kind, String period, BigDecimal amount, BigDecimal fee,
                         String status, String providerRef, String failureReason, String product, String recipient,
                         String voucherCode, UUID projectId, UUID facilityId, Instant createdAt, Instant settledAt) {}

    // A payout, and whether this request was a repeat of one we already had
    public record RequestResult(Payout payout, boolean replayed) {}

    // What we did with a message from the bank: applied it, or ignored it as a repeat
    public enum UpdateOutcome { APPLIED, DUPLICATE }

    // Turns one row of the payout table into a Payout
    private static final RowMapper<Payout> PAYOUT = (rs, i) -> new Payout(
            rs.getObject("id", UUID.class), rs.getObject("worker_id", UUID.class), rs.getString("kind"),
            rs.getString("pay_period"), Money.round(rs.getBigDecimal("amount")), Money.round(rs.getBigDecimal("fee")),
            rs.getString("status"), rs.getString("provider_ref"), rs.getString("failure_reason"),
            rs.getString("product"), rs.getString("recipient"), rs.getString("voucher_code"),
            rs.getObject("project_id", UUID.class), rs.getObject("facility_id", UUID.class),
            Times.instant(rs, "created_at"), Times.instant(rs, "settled_at"));

    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final Directory directory;
    private final Ledger ledger;
    private final FundingService funding;
    private final PayoutProvider provider;
    private final Essentials essentials;
    private final TransactionTemplate tx;

    public PayoutService(JdbcTemplate jdbc, Clock clock, Directory directory, Ledger ledger, FundingService funding,
                         PayoutProvider provider,
                         Essentials essentials, TransactionTemplate tx) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.directory = directory;
        this.ledger = ledger;
        this.funding = funding;
        this.provider = provider;
        this.essentials = essentials;
        this.tx = tx;
    }

    // A worker's balance for this month
    public Balance balance(UUID workerId) {
        Worker worker = directory.worker(workerId);
        return balance(worker, directory.employer(worker.employerId()), Times.period(clock.instant()),
                funding.terms(worker.employerId()));
    }

    // Work out a worker's balance for a month. terms = the lender's terms, or null when the employer pays.
    Balance balance(Worker worker, Employer employer, YearMonth period, FundingService.Terms terms) {
        String p = period.toString();
        UUID w = worker.id();
        // Add up this month's shifts (and, separately, the net from open shifts, which are paid in full)
        var shifts = jdbc.queryForMap("""
                select coalesce(sum(gross), 0) as gross, coalesce(sum(net), 0) as net,
                       coalesce(sum(net) filter (where open_shift_id is not null), 0) as instant_net
                from work_session where worker_id = ? and pay_period = ?""", w, p);
        // Add up this month's bonuses and milestones
        var extra = jdbc.queryForMap("""
                select coalesce(sum(gross), 0) as gross, coalesce(sum(net), 0) as net
                from extra_earning where worker_id = ? and pay_period = ?""", w, p);
        // Add up what has already gone out: early pay and essentials (with fees),
        // and payments made in full (open shifts and milestones). Failed payouts don't count.
        var paid = jdbc.queryForMap("""
                select coalesce(sum(amount + fee) filter (where kind in ('ADVANCE', 'ESSENTIAL')), 0) as taken,
                       coalesce(sum(amount) filter (where kind in ('BOUNTY', 'MILESTONE')), 0) as instant
                from payout where worker_id = ? and pay_period = ? and status in ('PENDING', 'SETTLED')""", w, p);

        // Earned this month, before and after deductions
        BigDecimal gross = Money.round(((BigDecimal) shifts.get("gross")).add((BigDecimal) extra.get("gross")));
        BigDecimal net = Money.round(((BigDecimal) shifts.get("net")).add((BigDecimal) extra.get("net")));
        // Bounty shifts and milestone pay are paid in full straight away, so they don't count toward advances
        BigDecimal instantEarned = Money.round(((BigDecimal) shifts.get("instant_net")).add((BigDecimal) extra.get("net")));
        // Early pay can only come from the rest
        BigDecimal base = net.subtract(instantEarned).max(BigDecimal.ZERO);
        BigDecimal taken = Money.round((BigDecimal) paid.get("taken"));
        BigDecimal instantPaid = Money.round((BigDecimal) paid.get("instant"));
        // The limit (such as 50% of that, rounded down), what's left of it, and what's still to come on payday
        BigDecimal limit = Money.floor(base.multiply(employer.advanceLimitPct()));
        BigDecimal left = Money.round(limit.subtract(taken).max(BigDecimal.ZERO));
        // With a lender, early pay also stays within what's left of the lender's limit, and stops when the lender's does
        BigDecimal available = terms == null ? left : terms.stop() != null ? Money.ZERO : left.min(terms.room());
        BigDecimal fee = terms == null ? employer.payoutFee() : terms.facility().fee();
        BigDecimal owed = Money.round(net.subtract(instantPaid).subtract(taken));
        return new Balance(p, gross, net, instantPaid, base, employer.advanceLimitPct(), limit, taken, available,
                owed, fee, employer.minPayout(), left, terms == null ? null : terms.facility().id(),
                terms == null ? null : terms.facility().lenderName(), terms == null ? null : pausedMessage(terms.stop()));
    }

    // What a worker is told when early pay is stopped. It never mentions the employer's own debts.
    private static String pausedMessage(FundingService.Stop stop) {
        if (stop == null) return null;
        return (stop == FundingService.Stop.LIMIT_REACHED
                ? "Early pay has reached its limit for now." : "Early pay is paused right now.")
                + " What you've earned is still owed to you on payday.";
    }

    /**
     * An early payout from the advance limit. Sending the same Idempotency-Key again returns the
     * first payout instead of paying twice.
     */
    // A worker asks for early pay that their employer pays for
    @Transactional
    public RequestResult request(UUID workerId, BigDecimal amount, String idempotencyKey) {
        return request(workerId, amount, idempotencyKey, null);
    }

    /**
     * The same, saying which agreement the worker was shown and agreed to (null = the employer's own money).
     * If the funder has changed since, nothing is paid until they've seen the new one.
     */
    @Transactional
    public RequestResult request(UUID workerId, BigDecimal amount, String idempotencyKey, UUID agreedFacilityId) {
        // Check the request id and the amount
        checkKey(idempotencyKey);
        checkAmount(amount);
        Worker worker = directory.lockWorker(workerId); // one request per worker at a time
        // Seen this request before? Return the first answer instead of paying twice
        Payout existing = existing(workerId, idempotencyKey, amount);
        if (existing != null) return new RequestResult(existing, true);

        // This month must still be open; work out the worker's balance
        Employer employer = directory.employer(worker.employerId());
        YearMonth period = Times.period(clock.instant());
        assertPeriodOpen(employer.id(), period);
        // Hold the lender's agreement, so payouts under it run one at a time and can't pass its limit together
        FundingService.Terms terms = funding.lockTerms(employer.id());
        Balance balance = balance(worker, employer, period, terms);
        // The worker must have agreed to this funder and fee
        if (!Objects.equals(balance.facilityId(), agreedFacilityId)) {
            throw ApiException.conflict("terms_changed", "Who pays for early pay has changed. Check the fee and try again.");
        }
        // Stopped: paused, late, or the lender's limit is used up
        if (balance.paused() != null) {
            throw ApiException.unprocessable("early_pay_paused", balance.paused());
        }
        BigDecimal fee = balance.fee();
        BigDecimal value = Money.round(amount);
        // Not below the employer's minimum
        if (value.compareTo(employer.minPayout()) < 0) {
            throw ApiException.unprocessable("below_minimum", "The smallest payout is R" + employer.minPayout());
        }
        // The amount plus the fee must fit in what's available
        BigDecimal total = value.add(fee);
        if (total.compareTo(balance.available()) > 0) {
            throw ApiException.unprocessable("insufficient_earned_wages",
                    "You can take up to R%s right now (fee R%s included)".formatted(
                            balance.available().subtract(fee).max(BigDecimal.ZERO), fee));
        }
        // Save the payout as PENDING
        UUID id = insert(workerId, "ADVANCE", idempotencyKey, period, value, fee, null, null, null, agreedFacilityId);
        // In the ledger: the worker is owed less (amount + fee) and the amount is on its way.
        // The fee belongs to whoever put up the money: income for the employer, or owed to the lender.
        ledger.post("PAYOUT_REQUESTED", id, worker.fullName() + " early payout R" + value, List.of(
                debit(Ledger.wagesPayable(workerId), Kind.LIABILITY, total),
                credit(Ledger.payoutClearing(employer.id()), Kind.LIABILITY, value),
                terms == null ? credit(Ledger.feeIncome(employer.id()), Kind.INCOME, fee)
                        : credit(Ledger.lenderPayable(employer.id(), terms.facility().lenderId()), Kind.LIABILITY, fee)));
        return new RequestResult(find(id), false);
    }

    /** Airtime, data, electricity or groceries from earned wages, with no fee. Settles at once. */
    // A worker buys an essential from their earned pay
    @Transactional
    public RequestResult buyEssential(UUID workerId, String type, String network, String recipient, BigDecimal amount,
                                      String idempotencyKey) {
        // Check the request id, the amount, and the product's own rules
        checkKey(idempotencyKey);
        checkAmount(amount);
        Essentials.Product product = essentials.product(type);
        BigDecimal value = Money.round(amount);
        String label = essentials.validate(product, network, recipient, value);
        // Lock the worker; a repeat of an earlier request returns the first answer
        Worker worker = directory.lockWorker(workerId);
        Payout existing = existing(workerId, idempotencyKey, amount);
        if (existing != null) return new RequestResult(existing, true);

        // This month must still be open, and the amount must fit in what's available (no fee here)
        Employer employer = directory.employer(worker.employerId());
        YearMonth period = Times.period(clock.instant());
        assertPeriodOpen(employer.id(), period);
        BigDecimal left = balance(worker, employer, period, funding.terms(employer.id())).essentialsAvailable();
        if (value.compareTo(left) > 0) {
            throw ApiException.unprocessable("insufficient_earned_wages",
                    "You can spend up to R" + left + " right now");
        }
        // Save the purchase, and record it in the ledger like early pay
        String to = recipient == null ? null : recipient.replace(" ", "");
        UUID id = insert(workerId, "ESSENTIAL", idempotencyKey, period, value, Money.ZERO, label, to, null, null);
        ledger.post("ESSENTIAL_BOUGHT", id, worker.fullName() + " bought " + label + " R" + value, List.of(
                debit(Ledger.wagesPayable(workerId), Kind.LIABILITY, value),
                credit(Ledger.payoutClearing(employer.id()), Kind.LIABILITY, value)));
        // Get the voucher or token code, and mark the purchase as done straight away
        String code = essentials.issue(product);
        jdbc.update("""
                update payout set status = 'SETTLED', voucher_code = ?, provider_ref = ?, settled_at = ? where id = ?""",
                code, "voucher_" + id, Times.db(clock.instant()), id);
        // The money leaves the employer's bank account
        ledger.post("ESSENTIAL_SETTLED", id, label + " issued", List.of(
                debit(Ledger.payoutClearing(employer.id()), Kind.LIABILITY, value),
                credit(Ledger.employerBank(employer.id()), Kind.ASSET, value)));
        return new RequestResult(find(id), false);
    }

    /**
     * A payout of earnings that are paid in full straight away (bounty shifts, milestones). Runs inside
     * the caller's transaction; the bank is called once that transaction commits.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public UUID createInstant(Worker worker, BigDecimal amount, String kind, String idempotencyKey, UUID projectId,
                              String memo) {
        // Nothing to pay
        BigDecimal value = Money.round(amount);
        if (value.signum() <= 0) return null;
        YearMonth period = Times.period(clock.instant());
        // Save the payout (no fee) and record it in the ledger
        UUID id = insert(worker.id(), kind, idempotencyKey, period, value, Money.ZERO, null, null, projectId, null);
        ledger.post("PAYOUT_REQUESTED", id, memo, List.of(
                debit(Ledger.wagesPayable(worker.id()), Kind.LIABILITY, value),
                credit(Ledger.payoutClearing(worker.employerId()), Kind.LIABILITY, value)));
        // Send it to the bank once everything is saved
        dispatchAfterCommit(id);
        return id;
    }

    // Wait until the transaction is saved before calling the bank, so we never pay for something
    // that then fails to save. With no transaction open, send it right away.
    private void dispatchAfterCommit(UUID payoutId) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    dispatch(payoutId);
                }
            });
        } else {
            dispatch(payoutId);
        }
    }

    /** Hands a committed payout to the bank. The claim update makes sure only one caller sends it. */
    public Payout dispatch(UUID payoutId) {
        // Mark the payout as being sent. Only one caller can do this; anyone else just gets the payout back.
        int claimed = jdbc.update(
                "update payout set provider_ref = 'claimed:' || id where id = ? and provider_ref is null and status = 'PENDING'",
                payoutId);
        if (claimed == 0) {
            return find(payoutId);
        }
        // Load the payout and the worker's bank details
        Payout p = find(payoutId);
        Worker worker = directory.worker(p.workerId());
        try {
            // Ask the bank to pay, and keep the bank's reference
            String ref = provider.send(new PayoutProvider.Instruction(p.id(), p.amount(), worker.fullName(),
                    worker.bankName(), worker.accountLast4(), "MVUZO " + p.period(), lenderOf(p)));
            jdbc.update("update payout set provider_ref = ? where id = ?", ref, payoutId);
        } catch (RuntimeException e) {
            // The bank refused straight away: give the money back
            log.warn("Provider rejected payout {}: {}", payoutId, e.getMessage());
            fail(payoutId, "Provider error: " + e.getMessage());
        }
        return find(payoutId);
    }

    /** Applies a bank webhook. Safe to receive the same event more than once. */
    @Transactional
    public UpdateOutcome applyProviderUpdate(String providerRef, String status, String reason) {
        // Find and lock the payout the bank is talking about
        Payout p = jdbc.query("select * from payout where provider_ref = ? for update", PAYOUT, providerRef)
                .stream().findFirst().orElseThrow(() -> ApiException.notFound("Payout"));
        // Already has that status: the bank sent the same message twice, so ignore it
        if (p.status().equals(status)) {
            return UpdateOutcome.DUPLICATE;
        }
        // Already finished the other way: that can't change any more
        if (!p.status().equals("PENDING")) {
            throw ApiException.conflict("payout_already_final", "Payout is already " + p.status());
        }
        // The money arrived: mark it settled, and take it from the right account in the ledger
        if (status.equals("SETTLED")) {
            Worker worker = directory.worker(p.workerId());
            UUID emp = worker.employerId();
            // Milestone pay comes out of the project's escrow, and lender-funded pay is now owed to the lender
            // (the employer's account isn't touched until it pays them back). The rest is the employer's money.
            UUID lender = lenderOf(p);
            Ledger.Leg source = p.projectId() != null
                    ? credit(Ledger.escrowCash(emp, p.projectId()), Kind.ASSET, p.amount())
                    : lender != null ? credit(Ledger.lenderPayable(emp, lender), Kind.LIABILITY, p.amount())
                    : credit(Ledger.employerBank(emp), Kind.ASSET, p.amount());
            jdbc.update("update payout set status = 'SETTLED', settled_at = ? where id = ?",
                    Times.db(clock.instant()), p.id());
            ledger.post("PAYOUT_SETTLED", p.id(), "Paid to " + worker.fullName() + " " + worker.bankName()
                    + " ****" + worker.accountLast4(), List.of(
                    debit(Ledger.payoutClearing(emp), Kind.LIABILITY, p.amount()),
                    source));
        // The payment failed: give the money back
        } else {
            reverse(p, reason == null ? "Failed at provider" : reason);
        }
        return UpdateOutcome.APPLIED;
    }

    /** Runs in its own transaction: it is called from dispatch, outside any transaction. */
    public void fail(UUID payoutId, String reason) {
        // Lock the payout and reverse it, unless it already finished
        tx.executeWithoutResult(status -> {
            Payout p = jdbc.query("select * from payout where id = ? for update", PAYOUT, payoutId).get(0);
            if (p.status().equals("PENDING")) {
                reverse(p, reason);
            }
        });
    }

    /** The money goes back to what the worker is owed; a failed bounty or milestone is then paid on payday. */
    private void reverse(Payout p, String reason) {
        // Mark it failed, with the reason
        jdbc.update("update payout set status = 'FAILED', failure_reason = ? where id = ?", reason, p.id());
        UUID employerId = directory.worker(p.workerId()).employerId();
        // Undo it in the ledger: the worker is owed the amount and the fee again
        List<Ledger.Leg> legs = new ArrayList<>();
        legs.add(debit(Ledger.payoutClearing(employerId), Kind.LIABILITY, p.amount()));
        // The fee goes back too, from whoever it was for
        UUID lender = lenderOf(p);
        legs.add(lender == null ? debit(Ledger.feeIncome(employerId), Kind.INCOME, p.fee())
                : debit(Ledger.lenderPayable(employerId, lender), Kind.LIABILITY, p.fee()));
        legs.add(credit(Ledger.wagesPayable(p.workerId()), Kind.LIABILITY, p.amount().add(p.fee())));
        ledger.post("PAYOUT_FAILED", p.id(), "Reversed: " + reason, legs);
    }

    // The lender who funded a payout, or null when it was the employer's money
    private UUID lenderOf(Payout p) {
        return p.facilityId() == null ? null : funding.facility(p.facilityId()).lenderId();
    }

    // Save a new payout as PENDING
    private UUID insert(UUID workerId, String kind, String key, YearMonth period, BigDecimal amount, BigDecimal fee,
                        String product, String recipient, UUID projectId, UUID facilityId) {
        return jdbc.queryForObject("""
                insert into payout(worker_id, kind, idempotency_key, pay_period, amount, fee, status, product, recipient,
                                   project_id, facility_id, created_at)
                values (?, ?, ?, ?, ?, ?, 'PENDING', ?, ?, ?, ?, ?) returning id""", UUID.class,
                workerId, kind, key, period.toString(), amount, fee, product, recipient, projectId, facilityId,
                Times.db(clock.instant()));
    }

    // A payout this worker already asked for with the same request id.
    // The same id with a different amount is a mistake, so refuse it.
    private Payout existing(UUID workerId, String key, BigDecimal amount) {
        Payout existing = jdbc.query("select * from payout where worker_id = ? and idempotency_key = ?",
                PAYOUT, workerId, key).stream().findFirst().orElse(null);
        if (existing != null && existing.amount().compareTo(amount) != 0) {
            throw ApiException.conflict("idempotency_key_reused", "This Idempotency-Key was already used for a different amount");
        }
        return existing;
    }

    // The request id must be there and not too long
    private static void checkKey(String key) {
        if (key == null || key.isBlank() || key.length() > 100) {
            throw ApiException.badRequest("idempotency_key_required",
                    "Send a unique Idempotency-Key header (up to 100 characters) with each request");
        }
    }

    // The amount must be more than 0, with at most 2 decimals (no fractions of a cent)
    private static void checkAmount(BigDecimal amount) {
        if (amount == null || amount.signum() <= 0 || amount.scale() > 2) {
            throw ApiException.badRequest("invalid_amount", "Amount must be a positive rand amount with at most 2 decimals");
        }
    }

    // Once a month's payroll is locked, no more payouts can come from it
    private void assertPeriodOpen(UUID employerId, YearMonth period) {
        Boolean locked = jdbc.queryForObject(
                "select exists(select 1 from payroll_run where employer_id = ? and pay_period = ?)",
                Boolean.class, employerId, period.toString());
        if (Boolean.TRUE.equals(locked)) {
            throw ApiException.unprocessable("period_locked", "Payroll for " + period + " is already closed");
        }
    }

    // Load one payout (or answer 404 Not Found)
    public Payout find(UUID id) {
        return jdbc.query("select * from payout where id = ?", PAYOUT, id).stream().findFirst()
                .orElseThrow(() -> ApiException.notFound("Payout"));
    }

    // A worker's most recent payouts
    public List<Payout> forWorker(UUID workerId, int limit) {
        return jdbc.query("select * from payout where worker_id = ? order by created_at desc limit ?",
                PAYOUT, workerId, limit);
    }

    // The most recent payouts across all of an employer's workers
    public List<Payout> forEmployer(UUID employerId, int limit) {
        return jdbc.query("""
                select p.* from payout p join worker w on w.id = p.worker_id
                where w.employer_id = ? order by p.created_at desc limit ?""", PAYOUT, employerId, limit);
    }
}
