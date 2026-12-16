package com.mvuzo.ledger;

import com.mvuzo.common.Money;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Append-only double-entry ledger. A journal's legs must sum to zero: checked here, and again by
 * a database trigger at commit. Mistakes are fixed with reversing journals, never edits.
 */
// How it works: every movement of money is a "journal" with two or more "legs".
// A leg adds money to an account (debit, a positive number) or takes it away (credit, a negative number).
// The legs of one journal always add up to exactly zero, so money is never created or lost by mistake.
@Component
public class Ledger {

    // The four kinds of account: what we have, what we owe, what we spend, and what we earn
    public enum Kind { ASSET, LIABILITY, EXPENSE, INCOME }

    /** amount: positive = debit, negative = credit. */
    public record Leg(String account, Kind kind, BigDecimal amount) {}

    // One account and the money on it
    public record AccountBalance(String code, String kind, BigDecimal balance) {}

    // A debit leg: the amount as a positive number
    public static Leg debit(String account, Kind kind, BigDecimal amount) {
        return new Leg(account, kind, Money.round(amount));
    }

    // A credit leg: the same amount made negative
    public static Leg credit(String account, Kind kind, BigDecimal amount) {
        return new Leg(account, kind, Money.round(amount).negate());
    }

    // Account codes
    // Each account's name is its type plus whose it is, such as "wages_payable:<worker id>"
    // The employer's cost of wages
    public static String wagesExpense(UUID employerId) { return "wages_expense:" + employerId; }
    // The employer's own UIF contribution
    public static String uifExpense(UUID employerId) { return "uif_expense:" + employerId; }
    // Tax the employer must still pay to SARS
    public static String payePayable(UUID employerId) { return "paye_payable:" + employerId; }
    // UIF the employer must still pay over
    public static String uifPayable(UUID employerId) { return "uif_payable:" + employerId; }
    // The employer's bank account
    public static String employerBank(UUID employerId) { return "employer_bank:" + employerId; }
    // Net pay a worker has earned but not been paid yet
    public static String wagesPayable(UUID workerId) { return "wages_payable:" + workerId; }
    // The Skills Development Levy (1% of payroll, for larger employers)
    public static String sdlExpense(UUID employerId) { return "sdl_expense:" + employerId; }
    public static String sdlPayable(UUID employerId) { return "sdl_payable:" + employerId; }
    // Employer contributions besides UIF and SDL, such as a pension fund
    public static String contributionsExpense(UUID employerId) { return "contributions_expense:" + employerId; }
    // Taken off pay, or added by the employer, and still to be paid over: medical aid, pension, garnishee orders
    public static String deductionsPayable(UUID employerId) { return "deductions_payable:" + employerId; }
    // Money set aside for one project
    public static String escrowCash(UUID employerId, UUID projectId) { return "escrow_cash:" + employerId + ":" + projectId; }
    // Money on its way to a worker's bank (sent, but the bank hasn't confirmed yet)
    public static String payoutClearing(UUID employerId) { return "payout_clearing:" + employerId; }
    // Fees earned on early payouts
    public static String feeIncome(UUID employerId) { return "fee_income:" + employerId; }
    // What the employer owes one lender: early pay the lender sent to workers, plus the lender's fees
    public static String lenderPayable(UUID employerId, UUID lenderId) { return "lender_payable:" + employerId + ":" + lenderId; }

    private final JdbcTemplate jdbc;

    public Ledger(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    // Record one journal. MANDATORY: only inside a transaction that's already open, so it saves
    // together with whatever caused it (a shift, a payout...) or not at all.
    @Transactional(propagation = Propagation.MANDATORY)
    public UUID post(String journalKind, UUID refId, String memo, List<Leg> legs) {
        // Keep only legs that actually move money, and add them up as we go
        List<Leg> real = new ArrayList<>();
        BigDecimal total = BigDecimal.ZERO;
        for (Leg leg : legs) {
            if (leg.amount().signum() != 0) {
                real.add(leg);
                total = total.add(leg.amount());
            }
        }
        // Money has to come from somewhere and go somewhere: at least two legs
        if (real.size() < 2) {
            throw new IllegalStateException("A journal needs at least two non-zero legs: " + journalKind);
        }
        // Debits and credits must cancel out exactly
        if (total.signum() != 0) {
            throw new IllegalStateException("Journal " + journalKind + " does not balance, out by " + total);
        }
        // Create any account that doesn't exist yet
        for (Leg leg : real) {
            jdbc.update("insert into ledger_account(code, kind) values (?, ?) on conflict (code) do nothing",
                    leg.account(), leg.kind().name());
        }
        // Save the journal and get its new id back
        UUID journalId = jdbc.queryForObject(
                "insert into journal(kind, ref_id, memo) values (?, ?, ?) returning id",
                UUID.class, journalKind, refId, memo);
        // Save all its legs in one go
        jdbc.batchUpdate("insert into posting(journal_id, account_code, amount) values (?, ?, ?)",
                real, real.size(), (ps, leg) -> {
                    ps.setObject(1, journalId);
                    ps.setString(2, leg.account());
                    ps.setBigDecimal(3, leg.amount());
                });
        return journalId;
    }

    /** Raw balance: debits minus credits. Liabilities and income come out negative. */
    public BigDecimal balance(String account) {
        // Add up every leg ever posted to this account
        return Money.orZero(jdbc.queryForObject(
                "select sum(amount) from posting where account_code = ?", BigDecimal.class, account));
    }

    // Every account of one employer (and of its workers) with its balance: the "trial balance"
    public List<AccountBalance> trialBalance(UUID employerId) {
        return jdbc.query("""
                select a.code, a.kind, coalesce(sum(p.amount), 0) as balance
                from ledger_account a
                left join posting p on p.account_code = a.code
                where a.code like '%:' || ?::text || '%'
                   or a.code in (select 'wages_payable:' || w.id from worker w where w.employer_id = ?)
                group by a.code, a.kind
                order by a.kind, a.code
                """, (rs, i) -> new AccountBalance(rs.getString("code"), rs.getString("kind"),
                        Money.round(rs.getBigDecimal("balance"))), employerId.toString(), employerId);
    }

    /** Sum of every posting ever made. Must always be exactly zero. */
    public BigDecimal grandTotal() {
        return Money.orZero(jdbc.queryForObject("select sum(amount) from posting", BigDecimal.class));
    }
}
