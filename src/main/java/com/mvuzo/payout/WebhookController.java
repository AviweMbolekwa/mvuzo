package com.mvuzo.payout;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mvuzo.common.ApiException;
import com.mvuzo.config.MvuzoProperties;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/** Settlement results from the payment provider. Rejects anything without a valid signature. */
@RestController
public class WebhookController {
    private final PayoutService payouts;
    private final MvuzoProperties props;
    private final ObjectMapper json;

    public WebhookController(PayoutService payouts, MvuzoProperties props, ObjectMapper json) {
        this.payouts = payouts;
        this.props = props;
        this.json = json;
    }

    @PostMapping("/webhooks/payouts")
    Map<String, String> receive(@RequestHeader(value = "X-Mvuzo-Signature", required = false) String signature,
                                @RequestBody String rawBody) {
        if (!WebhookSignature.verify(props.webhookSecret(), rawBody, signature)) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "bad_signature", "Webhook signature is missing or wrong");
        }
        JsonNode event;
        try {
            event = json.readTree(rawBody);
        } catch (Exception e) {
            throw ApiException.badRequest("invalid_event", "Webhook body is not valid JSON");
        }
        String ref = event.path("providerRef").asText("");
        String status = event.path("status").asText("");
        if (ref.isBlank() || !(status.equals("SETTLED") || status.equals("FAILED"))) {
            throw ApiException.badRequest("invalid_event", "Need providerRef and a status of SETTLED or FAILED");
        }
        String reason = event.hasNonNull("reason") ? event.get("reason").asText() : null;
        PayoutService.UpdateOutcome outcome = payouts.applyProviderUpdate(ref, status, reason);
        return Map.of("result", outcome.name().toLowerCase());
    }
}
