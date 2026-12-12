package com.mvuzo.config;

import org.apache.catalina.connector.Connector;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/**
 * In the "lan" profile the app is served over HTTPS so phones allow GPS and the camera. This keeps a
 * plain HTTP port open as well, for the fake bank's callbacks on this machine.
 */
@Configuration
@ConditionalOnProperty("mvuzo.extra-http-port")
public class HttpConnectorConfig {
    @Bean
    WebServerFactoryCustomizer<TomcatServletWebServerFactory> extraHttpPort(Environment env) {
        int port = env.getRequiredProperty("mvuzo.extra-http-port", Integer.class);
        return factory -> {
            Connector http = new Connector(TomcatServletWebServerFactory.DEFAULT_PROTOCOL);
            http.setPort(port);
            factory.addAdditionalTomcatConnectors(http);
        };
    }
}
