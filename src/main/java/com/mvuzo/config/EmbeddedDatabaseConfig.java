package com.mvuzo.config;

import com.zaxxer.hikari.HikariDataSource;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import javax.sql.DataSource;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Starts a local PostgreSQL 16 inside the app for development and tests. */
// Only switched on when mvuzo.embedded-db.enabled is true (the live website uses Neon instead)
@Configuration
@ConditionalOnProperty(name = "mvuzo.embedded-db.enabled", havingValue = "true")
public class EmbeddedDatabaseConfig {

    // Start the database; Spring calls close() on it when the app stops
    @Bean(destroyMethod = "close")
    EmbeddedPostgres embeddedPostgres(MvuzoProperties props) throws IOException {
        EmbeddedPostgres.Builder builder = EmbeddedPostgres.builder();
        // If we want to keep the data between restarts, store it in a fixed folder and port
        if (props.embeddedDb().persistent()) {
            Path dir = Path.of(props.embeddedDb().dataDir()).toAbsolutePath();
            Files.createDirectories(dir);
            builder.setDataDirectory(dir).setCleanDataDirectory(false).setPort(props.embeddedDb().port());
        }
        // Otherwise it starts empty each time (what the tests want)
        return builder.start();
    }

    // A pool of up to 10 open connections to that database, which the rest of the app uses
    @Bean(destroyMethod = "close")
    DataSource dataSource(EmbeddedPostgres pg) {
        HikariDataSource ds = new HikariDataSource();
        ds.setJdbcUrl(pg.getJdbcUrl("postgres", "postgres"));
        ds.setMaximumPoolSize(10);
        return ds;
    }
}
