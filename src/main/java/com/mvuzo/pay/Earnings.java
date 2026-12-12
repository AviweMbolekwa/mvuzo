package com.mvuzo.pay;

import static com.mvuzo.ledger.Ledger.credit;
import static com.mvuzo.ledger.Ledger.debit;

import com.mvuzo.common.Money;
import com.mvuzo.common.Times;
import com.mvuzo.employer.Directory.Worker;
import com.mvuzo.ledger.Ledger;
import com.mvuzo.ledger.Ledger.Kind;
import com.mvuzo.pay.PayCalculator.SessionPay;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.YearMonth;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Works out pay and posts it to the ledger, the same way for shifts, bonuses and milestones. */
@Component
public class Earnings {
    private final JdbcTemplate jdbc;
    private final PayCalculator pay;
    private final Ledger ledger;

    public Earnings(JdbcTemplate jdbc, PayCalculator pay, Ledger ledger) {
        this.jdbc = jdbc;
        this.pay = pay;
        this.ledger = ledger;
    }

    // This worker's tax rate, based on their hourly rate, usual hours and age
    public BigDecimal effectiveRate(Worker w) {
        return pay.effectivePayeRate(w.hourlyRate(), w.expectedMonthlyHours(), w.dateOfBirth());
    }

    /** Employee UIF already deducted this month, across shifts and other earnings, for the monthly cap. */
    public BigDecimal uifSoFar(UUID workerId, YearMonth period) {
        // The month as text, such as "2026-12"
        String p = period.toString();
        // Add the UIF from this month's shifts to the UIF from this month's bonuses and milestones
        return Money.orZero(jdbc.queryForObject("""
                select coalesce((select sum(uif) from work_session where worker_id = ? and pay_period = ?), 0)
                     + coalesce((select sum(uif) from extra_earning where worker_id = ? and pay_period = ?), 0)""",
                BigDecimal.class, workerId, p, workerId, p));
    }

    // Pay for a number of minutes worked in a given month
    public SessionPay forMinutes(Worker w, int minutes, YearMonth period) {
        return pay.forSession(w.hourlyRate(), minutes, effectiveRate(w), uifSoFar(w.id(), period));
    }

    /** Posts earned pay: wages expense against what the worker, SARS and the UIF are now owed. */
    // MANDATORY: must be called inside a transaction that's already open, so it saves together with its caller
    @Transactional(propagation = Propagation.MANDATORY)
    public void post(Worker w, String journalKind, UUID refId, String memo, SessionPay p) {
        // Nothing earned: nothing to record
        if (p.gross().signum() <= 0) return;
        UUID emp = w.employerId();
        // One journal entry. Debits and credits must add up to the same total (that's double-entry):
        ledger.post(journalKind, refId, memo, List.of(
                // the employer's wage cost goes up by the gross
                debit(Ledger.wagesExpense(emp), Kind.EXPENSE, p.gross()),
                // the worker is now owed their net pay
                credit(Ledger.wagesPayable(w.id()), Kind.LIABILITY, p.net()),
                // SARS is now owed the tax
                credit(Ledger.payePayable(emp), Kind.LIABILITY, p.paye()),
                // the UIF is now owed the worker's UIF
                credit(Ledger.uifPayable(emp), Kind.LIABILITY, p.uif()),
                // Employer's matching UIF contribution
                debit(Ledger.uifExpense(emp), Kind.EXPENSE, p.uif()),
                credit(Ledger.uifPayable(emp), Kind.LIABILITY, p.uif())));
    }

    /** Records a shift bonus or milestone payment as earnings and posts it. */
    @Transactional(propagation = Propagation.MANDATORY)
    public SessionPay recordExtra(Worker w, String kind, UUID refId, BigDecimal gross, Instant at, String memo) {
        // Which pay month this belongs to
        YearMonth period = Times.period(at);
        // Work out tax, UIF and net on the amount
        SessionPay p = pay.forGross(gross, effectiveRate(w), uifSoFar(w.id(), period));
        // Save it as an extra earning (so payslips and month-end can find it)
        jdbc.update("""
                insert into extra_earning(worker_id, kind, ref_id, pay_period, gross, paye, uif, net, created_at)
                values (?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                w.id(), kind, refId, period.toString(), p.gross(), p.paye(), p.uif(), p.net(), Times.db(at));
        // And record it in the ledger
        post(w, "EXTRA_EARNED", refId, memo, p);
        return p;
    }
}
