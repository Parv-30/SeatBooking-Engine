package com.ledger.gatewaysimulator.card;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationContext;

import static org.assertj.core.api.Assertions.assertThat;

/** SeatFlow's setting: no broker exists, and the upstream bank-rail flows are gone. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "sim.legacy.enabled=false", "spring.rabbitmq.host=127.0.0.1", "spring.rabbitmq.port=1"})
class LegacyDisabledIT extends CardTestSupport {

    @Autowired
    ApplicationContext context;
    @LocalServerPort
    int internal;

    @Test
    void startsHealthyWithoutABrokerAndServesNoLegacyRoute() {
        assertThat(send(internal, "GET", "/actuator/health", null).statusCode()).isEqualTo(200);
        assertThat(send(internal, "POST", "/simulator/deposits", "{}", "Content-Type", "application/json")
                .statusCode()).isEqualTo(404);
        assertThat(send(internal, "POST", "/webhooks/deposits", "{}", "Content-Type", "application/json")
                .statusCode()).isEqualTo(404);
        for (String bean : new String[]{"depositController", "withdrawalController",
                "ledgerTransactionPostedConsumer", "withdrawalTimeoutSweep", "outboxPollingPublisher"}) {
            assertThat(context.containsBean(bean)).as(bean).isFalse();
        }
    }
}
