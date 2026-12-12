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
// Only switched on when DATABASE_URL starts with "postgres" and we're not using the built-in database
@Configuration
@ConditionalOnExpression("'${DATABASE_URL:}'.startsWith('postgres') and '${mvuzo.embedded-db.enabled:false}' == 'false'")
public class DatabaseUrlConfig {

    // The three things Java needs to connect: the JDBC address, the user name and the password
    record Parts(String jdbcUrl, String user, String password) {}

    // Split a connection string such as postgresql://user:pass@host/db?sslmode=require into its parts
    static Parts parse(String url) {
        // Let Java's URI class do the splitting
        URI u = URI.create(url.trim());
        // "user:password" becomes ["user", "password"] (or nothing, if the string has no user)
        String[] userInfo = u.getRawUserInfo() == null ? new String[0] : u.getRawUserInfo().split(":", 2);
        // Keep the settings after the "?", one by one
        List<String> params = new ArrayList<>();
        if (u.getRawQuery() != null) {
            for (String param : u.getRawQuery().split("&")) {
                // channel_binding is a libpq setting the JDBC driver doesn't know
                if (!param.isBlank() && !param.startsWith("channel_binding=")) params.add(param);
            }
        }
        // Always use an encrypted connection, even if the string didn't ask for one
        if (params.stream().noneMatch(x -> x.startsWith("sslmode="))) params.add("sslmode=require");
        // Build the JDBC address: jdbc:postgresql://host[:port]/database?settings
        String jdbc = "jdbc:postgresql://" + u.getHost() + (u.getPort() > 0 ? ":" + u.getPort() : "")
                + u.getRawPath() + "?" + String.join("&", params);
        // User and password may contain escaped characters such as %40 for @, so decode them
        return new Parts(jdbc, userInfo.length > 0 ? decode(userInfo[0]) : null,
                userInfo.length > 1 ? decode(userInfo[1]) : null);
    }

    // Turn %40 back into @, and so on
    private static String decode(String s) {
        return URLDecoder.decode(s, StandardCharsets.UTF_8);
    }

    // The connection pool the rest of the app uses to talk to the database
    @Bean(destroyMethod = "close")
    DataSource dataSource(Environment env) {
        // Read DATABASE_URL and split it into its parts
        Parts p = parse(env.getRequiredProperty("DATABASE_URL"));
        HikariDataSource ds = new HikariDataSource();
        ds.setJdbcUrl(p.jdbcUrl());
        ds.setUsername(p.user());
        ds.setPassword(p.password());
        // At most 5 open connections: the free database plan allows only a few
        ds.setMaximumPoolSize(5);
        return ds;
    }
}
