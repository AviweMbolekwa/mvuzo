package com.mvuzo.payout;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mvuzo.config.MvuzoProperties;
import jakarta.annotation.PreDestroy;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/**
 * Stands in for a real payment partner. No money moves. It accepts the payout, then calls our
 * webhook a moment later, signed like a real provider would. Accounts ending in 0000 fail, so the
 * failure and reversal path can be seen.
 */
@Component
public class FakePayoutProvider implements PayoutProvider {
    private static final Logger log = LoggerFactory.getLogger(FakePayoutProvider.class);

    private final MvuzoProperties props;
    private final ObjectMapper json;
    // Used to send the pretend bank's message back to our own webhook address
    private final RestClient http = RestClient.create();
    // A timer that runs a job after a delay, in the background
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();

    public FakePayoutProvider(MvuzoProperties props, ObjectMapper json) {
        this.props = props;
        this.json = json;
    }

    @Override
    public String send(Instruction instruction) {
        // Accounts ending in 0000 pretend to be closed, so the payment fails
        return accept("0000".equals(instruction.accountLast4()));
    }

    @Override
    public String repayLender(Repayment repayment) {
        // The pretend employer always has the money
        return accept(false);
    }

    // Take a payment in, and answer on the webhook a moment later
    private String accept(boolean fail) {
        // Make up a reference number, like a real bank would give us
        String ref = "fake_" + UUID.randomUUID().toString().replace("-", "").substring(0, 20);
        // In normal use, answer by ourselves after a short delay (tests switch this off)
        if (props.fakeProvider().autoSettle()) {
            scheduler.schedule(() -> callWebhook(ref, fail), props.fakeProvider().delayMs(), TimeUnit.MILLISECONDS);
        }
        return ref;
    }

    // The message the bank sends back: which payment, and whether it went through
    public static Map<String, String> event(String providerRef, boolean fail) {
        Map<String, String> body = new LinkedHashMap<>();
        body.put("providerRef", providerRef);
        body.put("status", fail ? "FAILED" : "SETTLED");
        if (fail) body.put("reason", "Account closed");
        return body;
    }

    // Send that message to our webhook, signed with the shared secret like a real bank would
    private void callWebhook(String ref, boolean fail) {
        try {
            // Write the message as JSON text
            String body = json.writeValueAsString(event(ref, fail));
            // POST it to /webhooks/payouts with the signature in a header
            http.post().uri(props.publicBaseUrl() + "/webhooks/payouts")
                    .contentType(MediaType.APPLICATION_JSON)
                    .header("X-Mvuzo-Signature", WebhookSignature.sign(props.webhookSecret(), body))
                    .body(body)
                    .retrieve()
                    .toBodilessEntity();
        } catch (JsonProcessingException | RuntimeException e) {
            // Couldn't deliver it: note it in the log (the payout stays "sending")
            log.warn("Fake provider could not deliver webhook for {}: {}", ref, e.getMessage());
        }
    }

    // When the app shuts down, stop the background timer
    @PreDestroy
    void stop() {
        scheduler.shutdownNow();
    }
}
