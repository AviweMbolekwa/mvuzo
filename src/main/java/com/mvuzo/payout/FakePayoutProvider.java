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
    private final RestClient http = RestClient.create();
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();

    public FakePayoutProvider(MvuzoProperties props, ObjectMapper json) {
        this.props = props;
        this.json = json;
    }

    @Override
    public String send(Instruction instruction) {
        String ref = "fake_" + UUID.randomUUID().toString().replace("-", "").substring(0, 20);
        if (props.fakeProvider().autoSettle()) {
            boolean fail = "0000".equals(instruction.accountLast4());
            scheduler.schedule(() -> callWebhook(ref, fail), props.fakeProvider().delayMs(), TimeUnit.MILLISECONDS);
        }
        return ref;
    }

    public static Map<String, String> event(String providerRef, boolean fail) {
        Map<String, String> body = new LinkedHashMap<>();
        body.put("providerRef", providerRef);
        body.put("status", fail ? "FAILED" : "SETTLED");
        if (fail) body.put("reason", "Account closed");
        return body;
    }

    private void callWebhook(String ref, boolean fail) {
        try {
            String body = json.writeValueAsString(event(ref, fail));
            http.post().uri(props.publicBaseUrl() + "/webhooks/payouts")
                    .contentType(MediaType.APPLICATION_JSON)
                    .header("X-Mvuzo-Signature", WebhookSignature.sign(props.webhookSecret(), body))
                    .body(body)
                    .retrieve()
                    .toBodilessEntity();
        } catch (JsonProcessingException | RuntimeException e) {
            log.warn("Fake provider could not deliver webhook for {}: {}", ref, e.getMessage());
        }
    }

    @PreDestroy
    void stop() {
        scheduler.shutdownNow();
    }
}
