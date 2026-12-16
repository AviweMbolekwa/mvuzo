package com.mvuzo.simplepay;

import java.time.LocalDate;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

// The SimplePay settings from application.yml (every key that starts with "mvuzo.simplepay.")
@ConfigurationProperties("mvuzo.simplepay")
public record SimplePayProperties(
        // Where SimplePay's API lives
        String baseUrl,
        // The secret key SimplePay gave us; empty switches the whole feature off
        String apiKey,
        // Public holidays the President declared on top of the usual ones, such as an election day
        List<LocalDate> declaredHolidays) {

    // No list in the settings means no extra days
    public SimplePayProperties {
        declaredHolidays = declaredHolidays == null ? List.of() : List.copyOf(declaredHolidays);
    }

    // Is there a key to work with?
    public boolean ready() {
        return apiKey != null && !apiKey.isBlank();
    }

    // Never print the key, even if these settings end up in a log
    @Override
    public String toString() {
        return "SimplePayProperties[baseUrl=" + baseUrl + ", apiKey=" + (ready() ? "set" : "empty") + "]";
    }
}
