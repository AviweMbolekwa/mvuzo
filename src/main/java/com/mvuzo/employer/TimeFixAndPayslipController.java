package com.mvuzo.employer;

import com.mvuzo.auth.AuthFilter;
import com.mvuzo.common.Times;
import com.mvuzo.payroll.PayslipService;
import com.mvuzo.work.CorrectionService;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

// The employer's web addresses for time fixes (a worker forgot to clock out, and so on) and payslips.
// Every address here starts with /api/employer, so AuthFilter has already checked the employer key
// and put the employer's id on the request for us.
@RestController
@RequestMapping("/api/employer")
public class TimeFixAndPayslipController {

    private final CorrectionService corrections;
    private final PayslipService payslips;

    public TimeFixAndPayslipController(CorrectionService corrections, PayslipService payslips) {
        this.corrections = corrections;
        this.payslips = payslips;
    }

    // List every time fix the employer's workers have asked for
    @GetMapping("/corrections")
    List<CorrectionService.Correction> list(@RequestAttribute(AuthFilter.EMPLOYER_ID) UUID employerId) {
        return corrections.forEmployer(employerId);
    }

    // Approve one time fix (an optional note can come with it)
    @PostMapping("/corrections/{id}/approve")
    CorrectionService.Correction approve(@RequestAttribute(AuthFilter.EMPLOYER_ID) UUID employerId,
                                         @PathVariable UUID id, @RequestBody(required = false) Map<String, String> body) {
        return corrections.approve(employerId, id, body == null ? null : body.get("note"));
    }

    // Turn down one time fix (a reason is required, so the worker knows why)
    @PostMapping("/corrections/{id}/reject")
    CorrectionService.Correction reject(@RequestAttribute(AuthFilter.EMPLOYER_ID) UUID employerId,
                                        @PathVariable UUID id, @RequestBody Map<String, String> body) {
        return corrections.reject(employerId, id, body.get("reason"));
    }

    // One worker's payslip for one month, such as /payslips/2026-11/{workerId}
    @GetMapping("/payslips/{period}/{workerId}")
    PayslipService.Payslip payslip(@RequestAttribute(AuthFilter.EMPLOYER_ID) UUID employerId,
                                   @PathVariable String period, @PathVariable UUID workerId) {
        return payslips.forEmployer(employerId, workerId, Times.parsePeriod(period));
    }
}
