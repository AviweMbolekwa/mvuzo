package com.mvuzo.config;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class DatabaseUrlConfigTest {

    @Test
    void readsTheConnectionStringNeonHandsOut() {
        var p = DatabaseUrlConfig.parse(
                "postgresql://mvuzo_owner:p%40ss:word@ep-cool-name-123456.eu-central-1.aws.neon.tech/mvuzo?sslmode=require&channel_binding=require");
        assertThat(p.jdbcUrl()).isEqualTo("jdbc:postgresql://ep-cool-name-123456.eu-central-1.aws.neon.tech/mvuzo?sslmode=require");
        assertThat(p.user()).isEqualTo("mvuzo_owner");
        assertThat(p.password()).isEqualTo("p@ss:word");
    }

    @Test
    void addsSslWhenTheStringHasNone() {
        var p = DatabaseUrlConfig.parse("postgres://u:pw@db.example.com:6543/app");
        assertThat(p.jdbcUrl()).isEqualTo("jdbc:postgresql://db.example.com:6543/app?sslmode=require");
    }
}
