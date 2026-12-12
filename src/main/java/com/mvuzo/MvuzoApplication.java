package com.mvuzo;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

// The starting point of the whole app.
// @SpringBootApplication tells Spring to find every class in this package and wire them together.
// @ConfigurationPropertiesScan tells it to fill in settings classes such as MvuzoProperties.
@SpringBootApplication
@ConfigurationPropertiesScan
public class MvuzoApplication {
    public static void main(String[] args) {
        // Start the web server, connect to the database and get everything running
        SpringApplication.run(MvuzoApplication.class, args);
    }
}
