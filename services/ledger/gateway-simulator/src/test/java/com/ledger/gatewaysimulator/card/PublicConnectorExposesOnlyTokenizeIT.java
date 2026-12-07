package com.ledger.gatewaysimulator.card;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.RabbitMQContainer;

import static org.assertj.core.api.Assertions.assertThat;

/** Legacy flows on (the default), with a broker, as in the standalone stack. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "sim.public-port=0")
class PublicConnectorExposesOnlyTokenizeIT extends CardTestSupport {

    static final RabbitMQContainer rabbitmq = new RabbitMQContainer("rabbitmq:3.13-management");

    static {
        rabbitmq.start();
    }

    @DynamicPropertySource
    static void broker(DynamicPropertyRegistry registry) {
        registry.add("spring.rabbitmq.host", rabbitmq::getHost);
        registry.add("spring.rabbitmq.port", rabbitmq::getAmqpPort);
        registry.add("spring.rabbitmq.username", rabbitmq::getAdminUsername);
        registry.add("spring.rabbitmq.password", rabbitmq::getAdminPassword);
    }

    @Autowired
    ConnectorConfig connectors;
    @LocalServerPort
    int internal;

    @Test
    void thePublicPortServesNothingButTokenize() {
        int port = connectors.publicPort();
        assertThat(port).isPositive().isNotEqualTo(internal);

        String[][] requests = {
                {"GET", "/actuator/health"}, {"GET", "/actuator/prometheus"}, {"GET", "/error"}, {"GET", "/"},
                {"POST", "/v1/charges"}, {"POST", "/simulator/deposits"}, {"POST", "/webhooks/deposits"},
                {"GET", "/external-deposits/x"}, {"GET", "/v1/card-tokens"}, {"PUT", "/v1/card-tokens"},
                {"DELETE", "/v1/card-tokens"}, {"POST", "/v1/card-tokens/"}, {"POST", "//v1/charges"},
                {"POST", "/v1/card-tokens/../charges"}, {"POST", "/v1/card-tokens/%2e%2e/charges"},
                {"GET", "/actuator;x/health"}, {"OPTIONS", "/v1/charges"},
        };
        for (String[] r : requests) {
            // The service key must not open anything on the public port either.
            assertThat(send(port, r[0], r[1], null, "X-Sim-Service-Key", SERVICE_KEY).statusCode())
                    .as("%s %s", r[0], r[1]).isEqualTo(404);
        }
        assertThat(tokenize(port, card("4111111111111111", 12, 2030, "123")).statusCode()).isEqualTo(201);
    }

    @Test
    void onlyTheExactRawPathIsTokenizationOnThePublicPort() {
        String[] targets = {
                "/actuator/health/../../v1/card-tokens", "/actuator/health/%2e%2e/%2e%2e/v1/card-tokens",
                "/x/../v1/card-tokens", "/x/..;/v1/card-tokens", "/./v1/card-tokens", "//v1/card-tokens",
                "/v1//card-tokens", "/v1/card-tokens;a=b", "/v1;a=b/card-tokens", "/v1/%63ard-tokens",
        };
        for (String target : targets) {
            for (String method : new String[]{"POST", "OPTIONS"}) {
                assertThat(rawStatus(connectors.publicPort(), method, target,
                        card("4111111111111111", 12, 2030, "123"),
                        "Content-Type: application/json", "Authorization: Bearer " + KEY))
                        .as("%s %s", method, target).isEqualTo(404);
            }
        }
        assertThat(rawStatus(connectors.publicPort(), "POST", "/v1/card-tokens",
                card("4111111111111111", 12, 2030, "123"),
                "Content-Type: application/json", "Authorization: Bearer " + KEY)).isEqualTo(201);
    }

    /** Tomcat refuses TRACE before the filters run; its error dispatch must not reach {@code /error}. */
    @Test
    void traceIsNotAnsweredByTheErrorPageOnThePublicPort() {
        for (String target : new String[]{"/v1/card-tokens", "/actuator/health", "/anything"}) {
            assertThat(rawStatus(connectors.publicPort(), "TRACE", target, "")).as(target).isEqualTo(404);
        }
        // The internal port keeps Tomcat's answer.
        assertThat(rawStatus(internal, "TRACE", "/actuator/health", "")).isEqualTo(405);
    }

    @Test
    void theInternalKeyRuleReadsBothTheRawAndTheNormalisedPath() {
        for (String target : new String[]{"/actuator/../v1/card-tokens", "/x/..;/v1/card-tokens",
                "/v1/../actuator/health", "/v1/%2e%2e/actuator/health"}) {
            assertThat(rawStatus(internal, "POST", target, "")).as(target).isEqualTo(401);
        }
    }

    /** The router ignores matrix parameters, so the body guard must too. */
    @Test
    void aVariantOfTheTokenizePathOnTheInternalPortStillRefusesAFormBodyOrQuery() {
        String key = "X-Sim-Service-Key: " + SERVICE_KEY;
        for (String target : new String[]{"/v1/card-tokens;a=b", "/v1/%63ard-tokens"}) {
            assertThat(rawStatus(internal, "POST", target, "number=1", key,
                    "Content-Type: application/x-www-form-urlencoded")).as(target).isEqualTo(422);
            assertThat(rawStatus(internal, "POST", target + "?number=1", "{}", key,
                    "Content-Type: application/json")).as(target).isEqualTo(422);
        }
    }

    @Test
    void theInternalPortNeedsTheServiceKeyForCardRoutesOnly() {
        for (String path : new String[]{"/v1/charges", "/v1/card-tokens", "/v1;x/charges", "/%76%31/charges",
                "/v1/operations/by-key/a/resolve"}) {
            assertThat(send(internal, "POST", path, null).statusCode()).as(path).isEqualTo(401);
            assertThat(send(internal, "POST", path, null, "X-Sim-Service-Key", "wrong").statusCode())
                    .as(path).isEqualTo(401);
        }
        // Past the guard: the charge route refuses a request without a body itself.
        assertThat(send(internal, "POST", "/v1/charges", null, "X-Sim-Service-Key", SERVICE_KEY).statusCode())
                .isEqualTo(400);

        assertThat(send(internal, "GET", "/actuator/health", null).statusCode()).isEqualTo(200);
        assertThat(send(internal, "POST", "/simulator/deposits", "{}", "Content-Type", "application/json")
                .statusCode()).isEqualTo(400);
    }
}
