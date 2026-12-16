package com.mvuzo.funding;

import com.mvuzo.auth.AuthFilter;
import com.mvuzo.common.ApiException;
import com.mvuzo.config.MvuzoProperties;
import com.mvuzo.funding.FundingService.Facility;
import com.mvuzo.funding.FundingService.Lender;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** What the lender's page calls. */
// Addresses under /api/lender/ need the lender's key, which AuthFilter has already checked.
// Signing up (/api/lenders/sign-up) is the only one open to everybody.
@RestController
public class LenderController {

    // What the sign-up form sends
    public record SignUp(@NotBlank @Size(max = 120) String name, @NotBlank @Size(max = 30) String ncrNumber,
                         @NotBlank @Email @Size(max = 200) String contactEmail) {}

    // An offer to one employer: the most they may owe, the fee per payout, and the day of the next month it's repaid by
    public record Offer(@NotNull UUID employerId,
                        @NotNull @DecimalMin("500") @DecimalMax("10000000") @Digits(integer = 8, fraction = 2) BigDecimal limit,
                        @NotNull @DecimalMin("0") @DecimalMax("100") @Digits(integer = 3, fraction = 2) BigDecimal fee,
                        @NotNull @Min(1) @Max(28) Integer repayDay) {}

    private final FundingService funding;
    private final MvuzoProperties props;

    public LenderController(FundingService funding, MvuzoProperties props) {
        this.funding = funding;
        this.props = props;
    }

    // Whether the page should show the sign-up form
    @GetMapping("/api/lenders")
    Map<String, Object> info() {
        return Map.of("signUpOpen", signUpOpen());
    }

    // Never on the public demo, whatever the settings say: strangers shouldn't leave real details there
    private boolean signUpOpen() {
        return props.lenderSignUp() && !props.publicDemo().enabled();
    }

    // Open a lender account
    @PostMapping("/api/lenders/sign-up")
    @ResponseStatus(HttpStatus.CREATED)
    Map<String, Object> signUp(@Valid @RequestBody SignUp req) {
        // Switched off: act as if this address doesn't exist
        if (!signUpOpen()) throw ApiException.notFound("Sign-up");
        var created = funding.signUp(req.name(), req.ncrNumber(), req.contactEmail());
        // The key is only ever shown here, once
        return Map.of("lender", created.value(), "key", created.secret(),
                "note", "Keep this key safe. It is not shown again.");
    }

    // Everything the lender's page shows, in one answer
    @GetMapping("/api/lender/dashboard")
    Map<String, Object> dashboard(@RequestAttribute(AuthFilter.LENDER_ID) UUID lenderId) {
        Lender lender = funding.lender(lenderId);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("lender", lender);
        body.put("agreements", funding.statementsForLender(lenderId));
        body.put("offers", funding.offersFrom(lenderId));
        // Empty until the lender is verified
        body.put("applicants", funding.applicants(lenderId));
        return body;
    }

    // Offer to fund an employer
    @PostMapping("/api/lender/offers")
    @ResponseStatus(HttpStatus.CREATED)
    Facility offer(@RequestAttribute(AuthFilter.LENDER_ID) UUID lenderId, @Valid @RequestBody Offer req) {
        return funding.offer(lenderId, req.employerId(), req.limit(), req.fee(), req.repayDay());
    }

    // Take an offer back
    @PostMapping("/api/lender/offers/{id}/withdraw")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void withdraw(@RequestAttribute(AuthFilter.LENDER_ID) UUID lenderId, @PathVariable UUID id) {
        funding.withdraw(lenderId, id);
    }

    // Stop or restart new payouts under an agreement
    @PostMapping("/api/lender/agreements/{id}/pause")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void pause(@RequestAttribute(AuthFilter.LENDER_ID) UUID lenderId, @PathVariable UUID id,
               @RequestBody Map<String, Boolean> body) {
        // Say exactly which: a missing value must not restart payouts by accident
        Boolean paused = body.get("paused");
        if (paused == null) throw ApiException.badRequest("missing", "Send paused: true or false");
        funding.setPaused(lenderId, id, paused);
    }
}
