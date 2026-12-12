package com.mvuzo.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.ViewControllerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

// Tells the web server which page to show for the worker app's address
@Configuration
public class WebConfig implements WebMvcConfigurer {
    @Override
    public void addViewControllers(ViewControllerRegistry registry) {
        // "/app" without a slash at the end: send the browser to "/app/"
        registry.addRedirectViewController("/app", "/app/");
        // "/app/": show the worker app's page
        registry.addViewController("/app/").setViewName("forward:/app/index.html");
    }
}
