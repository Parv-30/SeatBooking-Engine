package com.ledger.gatewaysimulator.card;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * On Kubernetes Spring Boot would trust {@code X-Forwarded-For} by itself. No proxy is configured, so
 * a caller must not be able to pick its own rate-limit bucket with that header.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "sim.public-port=0", "sim.legacy.enabled=false", "spring.main.cloud-platform=kubernetes"})
class ForwardedHeadersIT extends CardTestSupport {

    @Autowired
    ConnectorConfig connectors;

    @Test
    void aForwardedForHeaderDoesNotChangeTheRateLimitBucket() {
        int status = 0;
        for (int i = 0; i < 11; i++) {
            status = send(connectors.publicPort(), "POST", "/v1/card-tokens",
                    card("4111111111111111", 12, 2030, "123"), "Content-Type", "application/json",
                    "Authorization", "Bearer " + KEY, "X-Forwarded-For", "203.0.113." + i).statusCode();
        }
        assertThat(status).isEqualTo(429);
    }
}
