package com.mvuzo.config;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

// Checks that the database address from Neon (and similar hosts) is turned into what Java's driver needs
class DatabaseUrlConfigTest {

    @Test
    // A made-up Neon address. The password "p@ss:word" is written p%40ss:word because @ has a special meaning in an address.
    void readsTheConnectionStringNeonHandsOut() {
        var p = DatabaseUrlConfig.parse(
                "postgresql://mvuzo_owner:p%40ss:word@ep-cool-name-123456.eu-central-1.aws.neon.tech/mvuzo?sslmode=require&channel_binding=require");
        // The driver's address keeps sslmode but drops channel_binding, and the name and password come out separately, decoded
        assertThat(p.jdbcUrl()).isEqualTo("jdbc:postgresql://ep-cool-name-123456.eu-central-1.aws.neon.tech/mvuzo?sslmode=require");
        assertThat(p.user()).isEqualTo("mvuzo_owner");
        assertThat(p.password()).isEqualTo("p@ss:word");
    }

    @Test
    // An address with no sslmode gets sslmode=require added, so the connection is always encrypted
    void addsSslWhenTheStringHasNone() {
        var p = DatabaseUrlConfig.parse("postgres://u:pw@db.example.com:6543/app");
        assertThat(p.jdbcUrl()).isEqualTo("jdbc:postgresql://db.example.com:6543/app?sslmode=require");
    }
}
