package com.mvuzo.funding;

import com.mvuzo.auth.AuthFilter;
import com.mvuzo.funding.FundingService.Lender;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import java.util.List;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** For Mvuzo's own staff: checking lenders. Switched off unless MVUZO_STAFF_KEY is set. */
// Each method asks for the STAFF mark that only AuthFilter can put on a request,
// so a request that somehow got around the filter is still refused
@RestController
@RequestMapping("/api/staff")
public class StaffController {

    // The decision on a lender: VERIFIED or SUSPENDED
    public record Decision(@NotBlank String status) {}

    private final FundingService funding;

    public StaffController(FundingService funding) {
        this.funding = funding;
    }

    // Every lender, those waiting first
    @GetMapping("/lenders")
    List<Lender> lenders(@RequestAttribute(AuthFilter.STAFF) Boolean staff) {
        return funding.lenders();
    }

    // Record the result of checking a lender's number on the NCR's register
    @PostMapping("/lenders/{id}/status")
    Lender setStatus(@RequestAttribute(AuthFilter.STAFF) Boolean staff, @PathVariable UUID id,
                     @Valid @RequestBody Decision req) {
        return funding.setStatus(id, req.status());
    }
}
