package com.mvuzo.config;

import java.math.BigDecimal;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("mvuzo")
public record MvuzoProperties(
        boolean seedDemo,
        String storageDir,
        String webhookSecret,
        String publicBaseUrl,
        EmbeddedDb embeddedDb,
        FakeProvider fakeProvider,
        Uif uif) {

    public record EmbeddedDb(boolean enabled, boolean persistent, String dataDir, int port) {}

    public record FakeProvider(boolean autoSettle, long delayMs) {}

    public record Uif(BigDecimal rate, BigDecimal monthlyCeiling) {}
}
