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
// "Ring-fenced" means the money is moved into its own account (escrow) and can only be used for this project.
// Statuses: a project is ACTIVE or CLOSED; a milestone is PENDING, RELEASED (paid) or CANCELLED.
@Service
public class ProjectService {

    // One milestone as the screen shows it, with the names of the workers on it
    public record MilestoneView(UUID id, String name, BigDecimal amount, String status, Instant releasedAt,
                                List<String> workers) {}

    // One project as the screen shows it. allocated = promised to milestones; released = already paid;
    // escrowBalance = money still in the project's account; unallocated = budget not yet promised to anyone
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

    // Start a project and set its budget aside
    @Transactional
    public ProjectView create(UUID employerId, String name, BigDecimal budget) {
        // The budget must be more than R0
        BigDecimal amount = Money.round(budget);
        if (amount.signum() <= 0) throw ApiException.badRequest("invalid_budget", "Budget must be more than R0");
        // Save the project as ACTIVE
        UUID id = jdbc.queryForObject("""
                insert into project(employer_id, name, budget, status, created_at)
                values (?, ?, ?, 'ACTIVE', ?) returning id""", UUID.class,
                employerId, name, amount, Times.db(clock.instant()));
        // Move the budget from the employer's bank account into the project's own account
        ledger.post("PROJECT_FUNDED", id, "Budget set aside for " + name, List.of(
                debit(Ledger.escrowCash(employerId, id), Kind.ASSET, amount),
                credit(Ledger.employerBank(employerId), Kind.ASSET, amount)));
        return view(employerId, id);
    }

    // Add a milestone: a piece of work, its amount and the workers who share it
    @Transactional
    public ProjectView addMilestone(UUID employerId, UUID projectId, String name, BigDecimal amount, List<UUID> workerIds) {
        // The project must exist and still be active
        lockActive(employerId, projectId);
        // The amount must be more than R0
        BigDecimal value = Money.round(amount);
        if (value.signum() <= 0) throw ApiException.badRequest("invalid_amount", "Amount must be more than R0");
        // Remove any worker listed twice; there must be at least one
        var workers = new LinkedHashSet<>(workerIds == null ? List.<UUID>of() : workerIds);
        if (workers.isEmpty()) throw ApiException.badRequest("no_workers", "Choose at least one worker");
        // Every worker must belong to this employer and still be active
        for (UUID w : workers) {
            if (!directory.workerOf(employerId, w).active()) {
                throw ApiException.unprocessable("inactive_worker", "One of the workers is no longer active");
            }
        }
        // The milestone can't be bigger than what's left of the budget
        BigDecimal unallocated = view(employerId, projectId).unallocated();
        if (value.compareTo(unallocated) > 0) {
            throw ApiException.unprocessable("over_budget", "Only R" + unallocated + " of the budget is left to allocate");
        }
        // Save the milestone as PENDING, and who's on it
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
        // The project must be active; lock the milestone, which must still be PENDING
        String project = lockActive(employerId, projectId);
        var m = jdbc.queryForMap("select * from milestone where id = ? and project_id = ? for update", milestoneId, projectId);
        if (!"PENDING".equals(m.get("status"))) {
            throw ApiException.conflict("not_pending", "This milestone is already " + String.valueOf(m.get("status")).toLowerCase());
        }
        // The workers on the milestone
        List<UUID> workerIds = jdbc.queryForList(
                "select worker_id from milestone_worker where milestone_id = ? order by worker_id", UUID.class, milestoneId);
        // Split the amount equally, rounding down to the cent.
        // The cents left over (the remainder) go to the first worker, so nothing is lost.
        BigDecimal amount = (BigDecimal) m.get("amount");
        BigDecimal share = amount.divide(BigDecimal.valueOf(workerIds.size()), 2, RoundingMode.DOWN);
        BigDecimal remainder = amount.subtract(share.multiply(BigDecimal.valueOf(workerIds.size())));
        Instant now = clock.instant();
        // Keep a running total of what's paid out to workers
        BigDecimal paidNet = Money.ZERO;
        // For each worker: record their share as earnings (tax and UIF taken off) and pay the net now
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
        // Mark the milestone as paid
        jdbc.update("update milestone set status = 'RELEASED', released_at = ? where id = ?", Times.db(now), milestoneId);
        return view(employerId, projectId);
    }

    // Cancel a milestone that hasn't been paid. No money moves: its amount simply becomes free to allocate again.
    @Transactional
    public ProjectView cancelMilestone(UUID employerId, UUID projectId, UUID milestoneId) {
        lockActive(employerId, projectId);
        // n = how many rows changed; 0 means it wasn't PENDING (already paid or cancelled)
        int n = jdbc.update("update milestone set status = 'CANCELLED' where id = ? and project_id = ? and status = 'PENDING'",
                milestoneId, projectId);
        if (n == 0) throw ApiException.conflict("not_pending", "Only a milestone that hasn't been paid can be cancelled");
        return view(employerId, projectId);
    }

    /** Closes the project and returns whatever is left of the budget to the employer. */
    @Transactional
    public ProjectView close(UUID employerId, UUID projectId) {
        // The project must be active
        String name = lockActive(employerId, projectId);
        // Don't close while a payout from this project is still on its way to a bank
        Long pending = jdbc.queryForObject(
                "select count(*) from payout where project_id = ? and status = 'PENDING'", Long.class, projectId);
        if (pending != null && pending > 0) {
            throw ApiException.unprocessable("payouts_pending", "Wait for this project's payouts to finish first");
        }
        // Cancel the milestones that were never paid
        jdbc.update("update milestone set status = 'CANCELLED' where project_id = ? and status = 'PENDING'", projectId);
        // Whatever is still in the project's account goes back to the employer's bank account
        BigDecimal left = ledger.balance(Ledger.escrowCash(employerId, projectId));
        if (left.signum() > 0) {
            ledger.post("PROJECT_CLOSED", projectId, "Unused budget returned from " + name, List.of(
                    debit(Ledger.employerBank(employerId), Kind.ASSET, left),
                    credit(Ledger.escrowCash(employerId, projectId), Kind.ASSET, left)));
        }
        // Mark the project closed
        jdbc.update("update project set status = 'CLOSED', closed_at = ? where id = ?", Times.db(clock.instant()), projectId);
        return view(employerId, projectId);
    }

    // All of an employer's projects (active ones first, newest first)
    public List<ProjectView> list(UUID employerId) {
        List<UUID> ids = jdbc.queryForList(
                "select id from project where employer_id = ? order by status, created_at desc", UUID.class, employerId);
        List<ProjectView> out = new ArrayList<>();
        for (UUID id : ids) out.add(view(employerId, id));
        return out;
    }

    // Load one project with its milestones and work out its totals
    public ProjectView view(UUID employerId, UUID projectId) {
        var p = jdbc.queryForList("select * from project where id = ? and employer_id = ?", projectId, employerId)
                .stream().findFirst().orElseThrow(() -> ApiException.notFound("Project"));
        // The milestones, each with its workers' names joined into one text ("Naledi, Sipho")
        List<MilestoneView> milestones = jdbc.query("""
                select m.*, coalesce(string_agg(w.full_name, ', ' order by w.full_name), '') as names
                from milestone m
                left join milestone_worker mw on mw.milestone_id = m.id
                left join worker w on w.id = mw.worker_id
                where m.project_id = ? group by m.id order by m.created_at""", (rs, i) -> new MilestoneView(
                rs.getObject("id", UUID.class), rs.getString("name"), Money.round(rs.getBigDecimal("amount")),
                rs.getString("status"), Times.instant(rs, "released_at"),
                rs.getString("names").isEmpty() ? List.of() : List.of(rs.getString("names").split(", "))), projectId);
        // Add up what's promised (everything not cancelled) and what's paid (released)
        BigDecimal allocated = Money.ZERO, released = Money.ZERO;
        for (MilestoneView m : milestones) {
            if (!m.status().equals("CANCELLED")) allocated = allocated.add(m.amount());
            if (m.status().equals("RELEASED")) released = released.add(m.amount());
        }
        // Unallocated = budget - allocated; the escrow balance comes from the ledger
        BigDecimal budget = Money.round((BigDecimal) p.get("budget"));
        return new ProjectView(projectId, (String) p.get("name"), budget, (String) p.get("status"), allocated, released,
                ledger.balance(Ledger.escrowCash(employerId, projectId)), budget.subtract(allocated),
                toInstant(p.get("created_at")), toInstant(p.get("closed_at")), milestones);
    }

    // Lock a project of this employer, check it's still active, and return its name
    private String lockActive(UUID employerId, UUID projectId) {
        var row = jdbc.queryForList("select name, status from project where id = ? and employer_id = ? for update",
                projectId, employerId).stream().findFirst().orElseThrow(() -> ApiException.notFound("Project"));
        if (!"ACTIVE".equals(row.get("status"))) throw ApiException.conflict("closed", "This project is closed");
        return (String) row.get("name");
    }

    // The database driver can hand back a date in a few forms; turn any of them into an Instant
    private static Instant toInstant(Object value) {
        if (value == null) return null;
        if (value instanceof java.sql.Timestamp t) return t.toInstant();
        if (value instanceof java.time.OffsetDateTime o) return o.toInstant();
        return Instant.parse(value.toString());
    }
}
