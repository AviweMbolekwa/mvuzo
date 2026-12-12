package com.mvuzo.employer;

import static com.mvuzo.ledger.Ledger.credit;
import static com.mvuzo.ledger.Ledger.debit;

import com.mvuzo.common.ApiException;
import com.mvuzo.common.Money;
import com.mvuzo.common.Times;
import com.mvuzo.ledger.Ledger;
import com.mvuzo.ledger.Ledger.Kind;
import com.mvuzo.pay.Earnings;
import com.mvuzo.pay.PayCalculator.SessionPay;
import com.mvuzo.payout.PayoutService;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Ring-fenced project budgets. The employer puts the budget aside up front; when a manager verifies
 * a milestone, the workers on it are paid their share straight from that budget.
 */
@Service
public class ProjectService {

    public record MilestoneView(UUID id, String name, BigDecimal amount, String status, Instant releasedAt,
                                List<String> workers) {}

    public record ProjectView(UUID id, String name, BigDecimal budget, String status, BigDecimal allocated,
                              BigDecimal released, BigDecimal escrowBalance, BigDecimal unallocated,
                              Instant createdAt, Instant closedAt, List<MilestoneView> milestones) {}

    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final Directory directory;
    private final Ledger ledger;
    private final Earnings earnings;
    private final PayoutService payouts;

    public ProjectService(JdbcTemplate jdbc, Clock clock, Directory directory, Ledger ledger, Earnings earnings,
                          PayoutService payouts) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.directory = directory;
        this.ledger = ledger;
        this.earnings = earnings;
        this.payouts = payouts;
    }

    @Transactional
    public ProjectView create(UUID employerId, String name, BigDecimal budget) {
        BigDecimal amount = Money.round(budget);
        if (amount.signum() <= 0) throw ApiException.badRequest("invalid_budget", "Budget must be more than R0");
        UUID id = jdbc.queryForObject("""
                insert into project(employer_id, name, budget, status, created_at)
                values (?, ?, ?, 'ACTIVE', ?) returning id""", UUID.class,
                employerId, name, amount, Times.db(clock.instant()));
        ledger.post("PROJECT_FUNDED", id, "Budget set aside for " + name, List.of(
                debit(Ledger.escrowCash(employerId, id), Kind.ASSET, amount),
                credit(Ledger.employerBank(employerId), Kind.ASSET, amount)));
        return view(employerId, id);
    }

    @Transactional
    public ProjectView addMilestone(UUID employerId, UUID projectId, String name, BigDecimal amount, List<UUID> workerIds) {
        lockActive(employerId, projectId);
        BigDecimal value = Money.round(amount);
        if (value.signum() <= 0) throw ApiException.badRequest("invalid_amount", "Amount must be more than R0");
        var workers = new LinkedHashSet<>(workerIds == null ? List.<UUID>of() : workerIds);
        if (workers.isEmpty()) throw ApiException.badRequest("no_workers", "Choose at least one worker");
        for (UUID w : workers) {
            if (!directory.workerOf(employerId, w).active()) {
                throw ApiException.unprocessable("inactive_worker", "One of the workers is no longer active");
            }
        }
        BigDecimal unallocated = view(employerId, projectId).unallocated();
        if (value.compareTo(unallocated) > 0) {
            throw ApiException.unprocessable("over_budget", "Only R" + unallocated + " of the budget is left to allocate");
        }
        UUID id = jdbc.queryForObject("""
                insert into milestone(project_id, name, amount, status, created_at)
                values (?, ?, ?, 'PENDING', ?) returning id""", UUID.class, projectId, name, value, Times.db(clock.instant()));
        for (UUID w : workers) {
            jdbc.update("insert into milestone_worker(milestone_id, worker_id) values (?, ?)", id, w);
        }
        return view(employerId, projectId);
    }

    /** Verifies a milestone: each worker's share becomes earnings and is paid out in full. */
    @Transactional
    public ProjectView verify(UUID employerId, UUID projectId, UUID milestoneId) {
        String project = lockActive(employerId, projectId);
        var m = jdbc.queryForMap("select * from milestone where id = ? and project_id = ? for update", milestoneId, projectId);
        if (!"PENDING".equals(m.get("status"))) {
            throw ApiException.conflict("not_pending", "This milestone is already " + String.valueOf(m.get("status")).toLowerCase());
        }
        List<UUID> workerIds = jdbc.queryForList(
                "select worker_id from milestone_worker where milestone_id = ? order by worker_id", UUID.class, milestoneId);
        BigDecimal amount = (BigDecimal) m.get("amount");
        BigDecimal share = amount.divide(BigDecimal.valueOf(workerIds.size()), 2, RoundingMode.DOWN);
        BigDecimal remainder = amount.subtract(share.multiply(BigDecimal.valueOf(workerIds.size())));
        Instant now = clock.instant();
        BigDecimal paidNet = Money.ZERO;
        for (int i = 0; i < workerIds.size(); i++) {
            Directory.Worker w = directory.worker(workerIds.get(i));
            BigDecimal gross = i == 0 ? share.add(remainder) : share;
            String memo = w.fullName() + ": " + m.get("name") + " (" + project + ")";
            SessionPay pay = earnings.recordExtra(w, "MILESTONE", milestoneId, gross, now, memo);
            payouts.createInstant(w, pay.net(), "MILESTONE", "milestone:" + milestoneId, projectId, memo + " paid");
            paidNet = paidNet.add(pay.net());
        }
        // Tax withheld goes to SARS from the employer's main account with the month's EMP201, not from the project
        BigDecimal withheld = amount.subtract(paidNet);
        if (withheld.signum() > 0) {
            ledger.post("MILESTONE_TAX", milestoneId, "Tax withheld on " + m.get("name") + " moved to the main account",
                    List.of(debit(Ledger.employerBank(employerId), Kind.ASSET, withheld),
                            credit(Ledger.escrowCash(employerId, projectId), Kind.ASSET, withheld)));
        }
        jdbc.update("update milestone set status = 'RELEASED', released_at = ? where id = ?", Times.db(now), milestoneId);
        return view(employerId, projectId);
    }

    @Transactional
    public ProjectView cancelMilestone(UUID employerId, UUID projectId, UUID milestoneId) {
        lockActive(employerId, projectId);
        int n = jdbc.update("update milestone set status = 'CANCELLED' where id = ? and project_id = ? and status = 'PENDING'",
                milestoneId, projectId);
        if (n == 0) throw ApiException.conflict("not_pending", "Only a milestone that hasn't been paid can be cancelled");
        return view(employerId, projectId);
    }

    /** Closes the project and returns whatever is left of the budget to the employer. */
    @Transactional
    public ProjectView close(UUID employerId, UUID projectId) {
        String name = lockActive(employerId, projectId);
        Long pending = jdbc.queryForObject(
                "select count(*) from payout where project_id = ? and status = 'PENDING'", Long.class, projectId);
        if (pending != null && pending > 0) {
            throw ApiException.unprocessable("payouts_pending", "Wait for this project's payouts to finish first");
        }
        jdbc.update("update milestone set status = 'CANCELLED' where project_id = ? and status = 'PENDING'", projectId);
        BigDecimal left = ledger.balance(Ledger.escrowCash(employerId, projectId));
        if (left.signum() > 0) {
            ledger.post("PROJECT_CLOSED", projectId, "Unused budget returned from " + name, List.of(
                    debit(Ledger.employerBank(employerId), Kind.ASSET, left),
                    credit(Ledger.escrowCash(employerId, projectId), Kind.ASSET, left)));
        }
        jdbc.update("update project set status = 'CLOSED', closed_at = ? where id = ?", Times.db(clock.instant()), projectId);
        return view(employerId, projectId);
    }

    public List<ProjectView> list(UUID employerId) {
        List<UUID> ids = jdbc.queryForList(
                "select id from project where employer_id = ? order by status, created_at desc", UUID.class, employerId);
        List<ProjectView> out = new ArrayList<>();
        for (UUID id : ids) out.add(view(employerId, id));
        return out;
    }

    public ProjectView view(UUID employerId, UUID projectId) {
        var p = jdbc.queryForList("select * from project where id = ? and employer_id = ?", projectId, employerId)
                .stream().findFirst().orElseThrow(() -> ApiException.notFound("Project"));
        List<MilestoneView> milestones = jdbc.query("""
                select m.*, coalesce(string_agg(w.full_name, ', ' order by w.full_name), '') as names
                from milestone m
                left join milestone_worker mw on mw.milestone_id = m.id
                left join worker w on w.id = mw.worker_id
                where m.project_id = ? group by m.id order by m.created_at""", (rs, i) -> new MilestoneView(
                rs.getObject("id", UUID.class), rs.getString("name"), Money.round(rs.getBigDecimal("amount")),
                rs.getString("status"), Times.instant(rs, "released_at"),
                rs.getString("names").isEmpty() ? List.of() : List.of(rs.getString("names").split(", "))), projectId);
        BigDecimal allocated = Money.ZERO, released = Money.ZERO;
        for (MilestoneView m : milestones) {
            if (!m.status().equals("CANCELLED")) allocated = allocated.add(m.amount());
            if (m.status().equals("RELEASED")) released = released.add(m.amount());
        }
        BigDecimal budget = Money.round((BigDecimal) p.get("budget"));
        return new ProjectView(projectId, (String) p.get("name"), budget, (String) p.get("status"), allocated, released,
                ledger.balance(Ledger.escrowCash(employerId, projectId)), budget.subtract(allocated),
                toInstant(p.get("created_at")), toInstant(p.get("closed_at")), milestones);
    }

    private String lockActive(UUID employerId, UUID projectId) {
        var row = jdbc.queryForList("select name, status from project where id = ? and employer_id = ? for update",
                projectId, employerId).stream().findFirst().orElseThrow(() -> ApiException.notFound("Project"));
        if (!"ACTIVE".equals(row.get("status"))) throw ApiException.conflict("closed", "This project is closed");
        return (String) row.get("name");
    }

    private static Instant toInstant(Object value) {
        if (value == null) return null;
        if (value instanceof java.sql.Timestamp t) return t.toInstant();
        if (value instanceof java.time.OffsetDateTime o) return o.toInstant();
        return Instant.parse(value.toString());
    }
}
