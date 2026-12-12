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
@Component
public class Ledger {

    public enum Kind { ASSET, LIABILITY, EXPENSE, INCOME }

    /** amount: positive = debit, negative = credit. */
    public record Leg(String account, Kind kind, BigDecimal amount) {}

    public record AccountBalance(String code, String kind, BigDecimal balance) {}

    public static Leg debit(String account, Kind kind, BigDecimal amount) {
        return new Leg(account, kind, Money.round(amount));
    }

    public static Leg credit(String account, Kind kind, BigDecimal amount) {
        return new Leg(account, kind, Money.round(amount).negate());
    }

    // Account codes
    public static String wagesExpense(UUID employerId) { return "wages_expense:" + employerId; }
    public static String uifExpense(UUID employerId) { return "uif_expense:" + employerId; }
    public static String payePayable(UUID employerId) { return "paye_payable:" + employerId; }
    public static String uifPayable(UUID employerId) { return "uif_payable:" + employerId; }
    public static String employerBank(UUID employerId) { return "employer_bank:" + employerId; }
    public static String wagesPayable(UUID workerId) { return "wages_payable:" + workerId; }
    public static String sdlExpense(UUID employerId) { return "sdl_expense:" + employerId; }
    public static String sdlPayable(UUID employerId) { return "sdl_payable:" + employerId; }
    public static String escrowCash(UUID employerId, UUID projectId) { return "escrow_cash:" + employerId + ":" + projectId; }
    public static String payoutClearing(UUID employerId) { return "payout_clearing:" + employerId; }
    public static String feeIncome(UUID employerId) { return "fee_income:" + employerId; }

    private final JdbcTemplate jdbc;

    public Ledger(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public UUID post(String journalKind, UUID refId, String memo, List<Leg> legs) {
        List<Leg> real = new ArrayList<>();
        BigDecimal total = BigDecimal.ZERO;
        for (Leg leg : legs) {
            if (leg.amount().signum() != 0) {
                real.add(leg);
                total = total.add(leg.amount());
            }
        }
        if (real.size() < 2) {
            throw new IllegalStateException("A journal needs at least two non-zero legs: " + journalKind);
        }
        if (total.signum() != 0) {
            throw new IllegalStateException("Journal " + journalKind + " does not balance, out by " + total);
        }
        for (Leg leg : real) {
            jdbc.update("insert into ledger_account(code, kind) values (?, ?) on conflict (code) do nothing",
                    leg.account(), leg.kind().name());
        }
        UUID journalId = jdbc.queryForObject(
                "insert into journal(kind, ref_id, memo) values (?, ?, ?) returning id",
                UUID.class, journalKind, refId, memo);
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
        return Money.orZero(jdbc.queryForObject(
                "select sum(amount) from posting where account_code = ?", BigDecimal.class, account));
    }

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
