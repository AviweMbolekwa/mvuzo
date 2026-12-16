package com.mvuzo.payout;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mvuzo.common.ApiException;
import com.mvuzo.config.MvuzoProperties;
import com.mvuzo.funding.RepaymentService;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/** Settlement results from the payment provider. Rejects anything without a valid signature. */
// A "webhook" is the bank calling US back to say whether a payment went through or failed
@RestController
public class WebhookController {
    private final PayoutService payouts;
    private final RepaymentService repayments;
    private final MvuzoProperties props;
    private final ObjectMapper json;

    // Spring hands us the objects we need (this is called dependency injection)
    public WebhookController(PayoutService payouts, RepaymentService repayments, MvuzoProperties props,
                             ObjectMapper json) {
        this.payouts = payouts;
        this.repayments = repayments;
        this.props = props;
        this.json = json;
    }

    // The bank sends a POST request to this address
    @PostMapping("/webhooks/payouts")
    Map<String, String> receive(@RequestHeader(value = "X-Mvuzo-Signature", required = false) String signature,
                                @RequestBody String rawBody) {
        // Check the signature first, so nobody can pretend to be the bank
        if (!WebhookSignature.verify(props.webhookSecret(), rawBody, signature)) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "bad_signature", "Webhook signature is missing or wrong");
        }
        // Read the message as JSON
        JsonNode event;
        try {
            event = json.readTree(rawBody);
        } catch (Exception e) {
            throw ApiException.badRequest("invalid_event", "Webhook body is not valid JSON");
        }
        // Which payment it's about, and what happened to it
        String ref = event.path("providerRef").asText("");
        String status = event.path("status").asText("");
        // Both must be there, and the status must be one we understand
        if (ref.isBlank() || !(status.equals("SETTLED") || status.equals("FAILED"))) {
            throw ApiException.badRequest("invalid_event", "Need providerRef and a status of SETTLED or FAILED");
        }
        // If the payment failed, the bank may say why
        String reason = event.hasNonNull("reason") ? event.get("reason").asText() : null;
        // Record the result. For a repayment to a lender: paid back, or still owed.
        // For a worker's payout: paid, or the money goes back to their balance.
        PayoutService.UpdateOutcome outcome = repayments.knows(ref)
                ? repayments.applyProviderUpdate(ref, status, reason)
                : payouts.applyProviderUpdate(ref, status, reason);
        // Tell the bank what we did with its message
        return Map.of("result", outcome.name().toLowerCase());
    }
}
