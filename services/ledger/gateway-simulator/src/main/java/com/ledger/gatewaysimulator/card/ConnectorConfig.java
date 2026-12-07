package com.ledger.gatewaysimulator.card;

import org.apache.catalina.connector.Connector;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.context.annotation.Configuration;

/**
 * The second, public connector. The internal one is Spring Boot's own ({@code server.port}); this one
 * is published to browsers and, through {@link ConnectorGuardFilter}, serves tokenization only.
 */
@Configuration
@ConditionalOnProperty(name = "sim.card.enabled", havingValue = "true", matchIfMissing = true)
class ConnectorConfig implements WebServerFactoryCustomizer<TomcatServletWebServerFactory> {

    private final Connector publicConnector;

    /** {@code -1}: no public connector. {@code 0}: a random free port. */
    ConnectorConfig(@Value("${sim.public-port:8085}") int port) {
        if (port < 0) {
            publicConnector = null;
        } else {
            publicConnector = new Connector(TomcatServletWebServerFactory.DEFAULT_PROTOCOL);
            publicConnector.setPort(port);
        }
    }

    @Override
    public void customize(TomcatServletWebServerFactory factory) {
        if (publicConnector != null) {
            factory.addAdditionalConnectors(publicConnector);
        }
    }

    /** The bound port, or -1 without a public connector. */
    int publicPort() {
        return publicConnector == null ? -1 : publicConnector.getLocalPort();
    }

    /** Compares with the port actually bound, never with the configured value. */
    boolean isPublic(int localPort) {
        return publicConnector != null && localPort == publicConnector.getLocalPort();
    }
}
