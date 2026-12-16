package com.mvuzo.config;

import java.math.BigDecimal;
import org.springframework.boot.context.properties.ConfigurationProperties;

// The app's settings. Spring fills these in from application.yml (every key that starts with "mvuzo.")
@ConfigurationProperties("mvuzo")
public record MvuzoProperties(
        // Create a made-up company when the app starts (for trying it out locally)
        boolean seedDemo,
        // Save clock-in selfies to disk (switched off on the public website)
        boolean keepSelfies,
        // The folder where files such as selfies are saved
        String storageDir,
        // The shared secret the bank uses to sign its messages to us
        String webhookSecret,
        // The address this app can be reached on (used to build links)
        String publicBaseUrl,
        // Settings for the database that runs inside the app during development
        EmbeddedDb embeddedDb,
        // Settings for the pretend bank
        FakeProvider fakeProvider,
        // Unemployment Insurance Fund rate and its monthly ceiling
        Uif uif,
        // Settings for the public "Try the demo" website
        PublicDemo publicDemo,
        // Whether lenders can open an account themselves (switched off on the public website)
        boolean lenderSignUp,
        // The key Mvuzo's own staff use to check lenders; empty switches the staff pages off
        String staffKey) {

    /** The public website: every visitor gets their own demo company, wiped nightly. */
    // perVisitorPerHour / perDay / atOnce are limits so nobody can overload the site
    public record PublicDemo(boolean enabled, int perVisitorPerHour, int perDay, int atOnce) {}

    // persistent = keep the data between restarts; dataDir and port say where it lives
    public record EmbeddedDb(boolean enabled, boolean persistent, String dataDir, int port) {}

    // autoSettle = the pretend bank answers by itself after delayMs milliseconds
    public record FakeProvider(boolean autoSettle, long delayMs) {}

    // rate = the share of pay taken for UIF (1%); monthlyCeiling = the most pay it's charged on
    public record Uif(BigDecimal rate, BigDecimal monthlyCeiling) {}
}
