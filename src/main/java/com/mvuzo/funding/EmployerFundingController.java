package com.mvuzo.funding;

import com.mvuzo.auth.AuthFilter;
import com.mvuzo.common.ApiException;
import com.mvuzo.common.Times;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** The employer dashboard's Funding tab: who pays for early pay. */
@RestController
@RequestMapping("/api/employer/funding")
public class EmployerFundingController {

    // Which lender and which month to pay back. The amount is worked out here, never sent.
    public record Repay(@NotNull UUID facilityId, @NotBlank String period) {}

    private final FundingService funding;
    private final RepaymentService repayments;
    private final JdbcTemplate jdbc;

    public EmployerFundingController(FundingService funding, RepaymentService repayments, JdbcTemplate jdbc) {
        this.funding = funding;
        this.repayments = repayments;
        this.jdbc = jdbc;
    }

    // Everything the Funding tab shows
    @GetMapping
    Map<String, Object> funding(@RequestAttribute(AuthFilter.EMPLOYER_ID) UUID employerId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("seeking", jdbc.queryForObject("select seeking_funding from employer where id = ?", Boolean.class, employerId));
        body.put("offers", funding.offersTo(employerId));
        body.put("agreements", funding.statementsForEmployer(employerId));
        body.put("late", funding.isLate(employerId));
        return body;
    }

    // Agree (or stop agreeing) to be shown to verified lenders
    @PostMapping("/seeking")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void seeking(@RequestAttribute(AuthFilter.EMPLOYER_ID) UUID employerId, @RequestBody Map<String, Boolean> body) {
        // Consent has to be said outright
        Boolean seeking = body.get("seeking");
        if (seeking == null) throw ApiException.badRequest("missing", "Send seeking: true or false");
        funding.setSeeking(employerId, seeking);
    }

    // Accept an offer
    @PostMapping("/offers/{id}/accept")
    FundingService.Facility accept(@RequestAttribute(AuthFilter.EMPLOYER_ID) UUID employerId, @PathVariable UUID id) {
        return funding.accept(employerId, id);
    }

    // Turn an offer down
    @PostMapping("/offers/{id}/decline")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void decline(@RequestAttribute(AuthFilter.EMPLOYER_ID) UUID employerId, @PathVariable UUID id) {
        funding.decline(employerId, id);
    }

    // End the current agreement and go back to funding early pay ourselves
    @PostMapping("/end")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void end(@RequestAttribute(AuthFilter.EMPLOYER_ID) UUID employerId) {
        funding.end(employerId);
    }

    // Pay a lender back for a month (when payroll is late, or the first try failed)
    @PostMapping("/repayments")
    @ResponseStatus(HttpStatus.CREATED)
    RepaymentService.Repayment repay(@RequestAttribute(AuthFilter.EMPLOYER_ID) UUID employerId,
                                     @Valid @RequestBody Repay req) {
        return repayments.repay(employerId, req.facilityId(), Times.parsePeriod(req.period()));
    }
}
