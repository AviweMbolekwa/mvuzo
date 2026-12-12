package com.mvuzo.config;

import java.math.BigDecimal;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("mvuzo")
public record MvuzoProperties(
        boolean seedDemo,
        boolean keepSelfies,
        String storageDir,
        String webhookSecret,
        String publicBaseUrl,
        EmbeddedDb embeddedDb,
        FakeProvider fakeProvider,
        Uif uif,
        PublicDemo publicDemo) {

    /** The public website: every visitor gets their own demo company, wiped nightly. */
    public record PublicDemo(boolean enabled, int perVisitorPerHour, int perDay, int atOnce) {}

    public record EmbeddedDb(boolean enabled, boolean persistent, String dataDir, int port) {}

    public record FakeProvider(boolean autoSettle, long delayMs) {}

    public record Uif(BigDecimal rate, BigDecimal monthlyCeiling) {}
}
