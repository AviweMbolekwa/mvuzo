package com.mvuzo.payroll;

import com.mvuzo.payroll.PayrollService.Line;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** An outside payroll service (SimplePay) whose figures are paid instead of Mvuzo's own. */
public interface FinalPayroll {

    // One worker's final figures. gross = everything the employer pays for them this month;
    // employerOther = employer contributions besides UIF and SDL, such as a pension fund.
    record Figures(BigDecimal gross, BigDecimal paye, BigDecimal uif, BigDecimal netPay, BigDecimal employerUif,
                   BigDecimal sdl, BigDecimal employerOther) {}

    // waiting = what must still happen before payday (empty = ready); figures = per worker, complete only when ready
    record Answer(List<String> waiting, Map<UUID, Figures> figures) {}

    // Does this employer use the outside service?
    boolean decides(UUID employerId);

    // Where a locked month stands. hold = keep the rows from changing until the transaction ends.
    Answer ask(UUID runId, List<Line> lines, boolean hold);

    // Keep Mvuzo's own figures for comparison, just before they're replaced
    void keepOurs(UUID runId);
}
