package com.mvuzo.simplepay;

import com.mvuzo.common.Money;
import com.mvuzo.payroll.FinalPayroll;
import com.mvuzo.payroll.PayrollService.Line;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** Tells payroll whether SimplePay's figures for a month are final. Reads only our own database. */
@Component
public class SimplePayFinals implements FinalPayroll {

    private final JdbcTemplate jdbc;

    public SimplePayFinals(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public boolean decides(UUID employerId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "select exists(select 1 from simplepay_connection where employer_id = ?)", Boolean.class, employerId));
    }

    @Override
    public Answer ask(UUID runId, List<Line> lines, boolean hold) {
        // Every payslip sent for this month
        Map<UUID, Map<String, Object>> slips = new HashMap<>();
        for (Map<String, Object> s : jdbc.queryForList("select * from simplepay_slip where run_id = ?"
                + (hold ? " for update" : ""), runId)) {
            slips.put((UUID) s.get("worker_id"), s);
        }
        // Sort the workers by what's still missing
        List<String> notSent = new ArrayList<>(), notFinal = new ArrayList<>(), wrongEarly = new ArrayList<>();
        Map<UUID, Figures> figures = new HashMap<>();
        for (Line l : lines) {
            Map<String, Object> s = slips.get(l.workerId());
            if (s == null || !s.get("status").equals("SENT")) {
                notSent.add(l.workerName());
            } else if (!(Boolean) s.get("finalised") || s.get("net_pay") == null || s.get("early_pay") == null) {
                notFinal.add(l.workerName());
            } else if (amount(s, "early_pay").compareTo(l.advances().add(l.fees())) != 0) {
                // Paying on this payslip would give the worker their early pay twice, or take it twice
                wrongEarly.add(l.workerName());
            } else {
                figures.put(l.workerId(), new Figures(amount(s, "gross"), amount(s, "paye"), amount(s, "uif"),
                        amount(s, "net_pay"), amount(s, "employer_uif"), amount(s, "sdl"), amount(s, "employer_other")));
            }
        }
        // Say it in plain words
        List<String> waiting = new ArrayList<>();
        if (!notSent.isEmpty()) {
            waiting.add(notSent.size() == lines.size() ? "Send the month to SimplePay."
                    : "Not in SimplePay yet: " + String.join(", ", notSent) + ".");
        }
        if (!notFinal.isEmpty()) {
            waiting.add("Finalise in SimplePay, then get its figures: " + String.join(", ", notFinal) + ".");
        }
        if (!wrongEarly.isEmpty()) {
            waiting.add("SimplePay's payslip takes off the wrong amount for early pay: " + String.join(", ", wrongEarly)
                    + ". Reopen it in SimplePay and send the month again.");
        }
        return new Answer(waiting, figures);
    }

    @Override
    public void keepOurs(UUID runId) {
        jdbc.update("""
                update simplepay_slip s set counted_gross = l.gross, counted_paye = l.paye_final,
                    counted_uif = l.uif, counted_net = l.net_due
                from payroll_line l where s.run_id = ? and l.run_id = s.run_id and l.worker_id = s.worker_id""", runId);
    }

    private static BigDecimal amount(Map<String, Object> slip, String column) {
        return Money.round((BigDecimal) slip.get(column));
    }
}
