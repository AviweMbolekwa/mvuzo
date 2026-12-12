package com.mvuzo.config;

import com.zaxxer.hikari.HikariDataSource;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import javax.sql.DataSource;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/**
 * Accepts DATABASE_URL in the form hosts like Neon hand out (postgresql://user:password@host/db?sslmode=require)
 * and turns it into a JDBC connection, so it can be pasted without editing.
 */
@Configuration
@ConditionalOnExpression("'${DATABASE_URL:}'.startsWith('postgres') and '${mvuzo.embedded-db.enabled:false}' == 'false'")
public class DatabaseUrlConfig {

    record Parts(String jdbcUrl, String user, String password) {}

    static Parts parse(String url) {
        URI u = URI.create(url.trim());
        String[] userInfo = u.getRawUserInfo() == null ? new String[0] : u.getRawUserInfo().split(":", 2);
        List<String> params = new ArrayList<>();
        if (u.getRawQuery() != null) {
            for (String param : u.getRawQuery().split("&")) {
                // channel_binding is a libpq setting the JDBC driver doesn't know
                if (!param.isBlank() && !param.startsWith("channel_binding=")) params.add(param);
            }
        }
        if (params.stream().noneMatch(x -> x.startsWith("sslmode="))) params.add("sslmode=require");
        String jdbc = "jdbc:postgresql://" + u.getHost() + (u.getPort() > 0 ? ":" + u.getPort() : "")
                + u.getRawPath() + "?" + String.join("&", params);
        return new Parts(jdbc, userInfo.length > 0 ? decode(userInfo[0]) : null,
                userInfo.length > 1 ? decode(userInfo[1]) : null);
    }

    private static String decode(String s) {
        return URLDecoder.decode(s, StandardCharsets.UTF_8);
    }

    @Bean(destroyMethod = "close")
    DataSource dataSource(Environment env) {
        Parts p = parse(env.getRequiredProperty("DATABASE_URL"));
        HikariDataSource ds = new HikariDataSource();
        ds.setJdbcUrl(p.jdbcUrl());
        ds.setUsername(p.user());
        ds.setPassword(p.password());
        ds.setMaximumPoolSize(5);
        return ds;
    }
}
