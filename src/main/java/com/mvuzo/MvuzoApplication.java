package com.mvuzo;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

@SpringBootApplication
@ConfigurationPropertiesScan
public class MvuzoApplication {
    public static void main(String[] args) {
        SpringApplication.run(MvuzoApplication.class, args);
    }
}
