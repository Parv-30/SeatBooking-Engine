package com.ledger.ledgerservice.webhook;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** With default dispatch settings a committed event is sent without anyone calling the dispatcher. */
@Testcontainers
@SpringBootTest(properties = {"holds.enabled=false", "ledger.outbox.enabled=false", "ledger.merchant.enabled=true"})
@ActiveProfiles("test")
class WebhookScheduleIT {

    private static final WebhookSink SINK = new WebhookSink();

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16.4")
            .withDatabaseName("ledger_db")
            .withUsername("ledger")
            .withPassword("ledger");

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("ledger.merchant.secret-keys", () -> "sk_test_k1_" + "a1".repeat(32));
        registry.add("ledger.merchant.webhook-secrets", () -> "whsec_test_only");
        registry.add("ledger.merchant.webhook-url", SINK::url);
    }

    @Autowired WebhookOutbox outbox;
    @Autowired PlatformTransactionManager transactionManager;

    @Test
    void theTimerDelivers() throws InterruptedException {
        UUID payment = UUID.randomUUID();
        UUID id = new TransactionTemplate(transactionManager).execute(tx -> outbox.enqueue("seatflow",
                "payment.failed", new WebhookData(payment, payment, "r", "failed", false, 1, "INR", "CARD",
                        null, "DECLINED", null)));

        long deadline = System.currentTimeMillis() + 10_000;
        while (SINK.received.isEmpty() && System.currentTimeMillis() < deadline) {
            Thread.sleep(100);
        }
        assertThat(SINK.received).extracting(WebhookSink.Delivery::eventId).contains(id.toString());
    }
}
