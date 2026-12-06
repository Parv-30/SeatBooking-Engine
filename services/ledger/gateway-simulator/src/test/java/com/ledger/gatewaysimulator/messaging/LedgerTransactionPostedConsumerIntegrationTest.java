package com.ledger.gatewaysimulator.messaging;

import com.ledger.gatewaysimulator.domain.ExternalWithdrawal;
import com.ledger.gatewaysimulator.repository.ExternalWithdrawalRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.RabbitMQContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@Testcontainers
@SpringBootTest
@ActiveProfiles("test")
class LedgerTransactionPostedConsumerIntegrationTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16.4")
            .withDatabaseName("gateway_sim_db").withUsername("gatewaysim").withPassword("gatewaysim");

    @Container
    static RabbitMQContainer rabbitmq = new RabbitMQContainer("rabbitmq:3.13-management");

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.rabbitmq.host", rabbitmq::getHost);
        registry.add("spring.rabbitmq.port", rabbitmq::getAmqpPort);
        registry.add("spring.rabbitmq.username", rabbitmq::getAdminUsername);
        registry.add("spring.rabbitmq.password", rabbitmq::getAdminPassword);
        // Keep the sweep out of the way.
        registry.add("gateway-sim.withdrawal-sweep.interval-ms", () -> "3600000");
    }

    @Autowired
    private RabbitTemplate rabbitTemplate;
    @Autowired
    private ExternalWithdrawalRepository withdrawalRepository;
    @Autowired
    private MeterRegistry meterRegistry;
    @Autowired
    private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void cleanUp() {
        withdrawalRepository.deleteAll();
    }

    private static Message buildMessage(String outboxEventId, String payload) {
        var builder = MessageBuilder.withBody(payload.getBytes(StandardCharsets.UTF_8))
                .setHeader(MessagingConstants.HEADER_AGGREGATE_ID, UUID.randomUUID().toString())
                .setHeader(MessagingConstants.HEADER_EVENT_TYPE, "TRANSACTION_POSTED")
                .setContentType("application/json");
        if (outboxEventId != null) {
            builder.setHeader(MessagingConstants.HEADER_OUTBOX_EVENT_ID, outboxEventId);
        }
        return builder.build();
    }

    private static String withdrawalPayload(UUID transactionId, String debitRef, String creditRef,
                                            long amountMinor, String currency) {
        return "{\"transactionId\":\"" + transactionId + "\"," +
                "\"debitAccountRef\":\"" + debitRef + "\"," +
                "\"creditAccountRef\":\"" + creditRef + "\"," +
                "\"amountMinor\":" + amountMinor + "," +
                "\"currency\":\"" + currency + "\"," +
                // Fields this consumer does not know about must be ignored.
                "\"debitAccountVersion\":7,\"creditAccountVersion\":3," +
                "\"transactionType\":\"WITHDRAWAL_EXTERNAL\"}";
    }

    private void send(String outboxEventId, String payload) {
        rabbitTemplate.send(MessagingConstants.LEDGER_EXCHANGE,
                MessagingConstants.TRANSACTION_POSTED_ROUTING_KEY, buildMessage(outboxEventId, payload));
    }

    private double counter(String name) {
        Counter counter = meterRegistry.find(name).counter();
        return counter == null ? 0.0 : counter.count();
    }

    /** Sends a valid marker withdrawal and waits for it: proves everything queued before it was consumed. */
    private void drainQueue() {
        UUID markerTransactionId = UUID.randomUUID();
        send(UUID.randomUUID().toString(),
                withdrawalPayload(markerTransactionId, "acct-marker", "external-clearing-USD", 100, "USD"));
        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(withdrawalRepository.findBySourceTransactionId(markerTransactionId)).isPresent());
    }

    private int processedEventRows(String eventId) {
        return jdbcTemplate.queryForObject("SELECT count(*) FROM processed_events WHERE event_id = ?::uuid",
                Integer.class, eventId);
    }

    @Test
    void firstDeliveryOfWithdrawalExternalEventCreatesExternalWithdrawalRow() {
        UUID transactionId = UUID.randomUUID();
        send(UUID.randomUUID().toString(),
                withdrawalPayload(transactionId, "acct-withdrawal-source", "external-clearing-USD", 25000, "USD"));

        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> {
            ExternalWithdrawal withdrawal = withdrawalRepository.findBySourceTransactionId(transactionId)
                    .orElseThrow();
            assertThat(withdrawal.getAccountRef()).isEqualTo("acct-withdrawal-source");
            assertThat(withdrawal.getAmountMinor()).isEqualTo(25000L);
            assertThat(withdrawal.getCurrency()).isEqualTo("USD");
            assertThat(withdrawal.getClearingAccountRef()).isEqualTo("external-clearing-USD");
        });
    }

    @Test
    void eurWithdrawalIntoTheEurClearingAccountIsRecorded() {
        UUID transactionId = UUID.randomUUID();
        send(UUID.randomUUID().toString(),
                withdrawalPayload(transactionId, "acct-eur-source", "external-clearing-EUR", 900, "EUR"));

        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> {
            ExternalWithdrawal withdrawal = withdrawalRepository.findBySourceTransactionId(transactionId).orElseThrow();
            assertThat(withdrawal.getCurrency()).isEqualTo("EUR");
            assertThat(withdrawal.getClearingAccountRef()).isEqualTo("external-clearing-EUR");
        });
    }

    @Test
    void transferTypedEventIsAckedAndIgnoredWithNoRowCreated() {
        UUID transactionId = UUID.randomUUID();
        String payload = "{\"transactionId\":\"" + transactionId + "\"," +
                "\"debitAccountRef\":\"acct-transfer-source\"," +
                "\"creditAccountRef\":\"acct-transfer-dest\"," +
                "\"amountMinor\":5000," +
                "\"currency\":\"USD\"," +
                "\"transactionType\":\"TRANSFER\"}";
        send(UUID.randomUUID().toString(), payload);

        // RabbitMQ delivers to a single queue consumer in order, so the marker appearing proves
        // the TRANSFER message was already consumed and acked (not stuck or requeued ahead of it).
        drainQueue();

        assertThat(withdrawalRepository.findBySourceTransactionId(transactionId)).isEmpty();
    }

    @Test
    void withdrawalExternalNotPaidIntoTheClearingAccountIsIgnored() {
        double before = counter("gateway_sim.withdrawal.ignored_non_clearing");
        UUID ownAccountsTransactionId = UUID.randomUUID();
        UUID wrongCurrencyClearingTransactionId = UUID.randomUUID();
        send(UUID.randomUUID().toString(),
                withdrawalPayload(ownAccountsTransactionId, "acct-a", "acct-b-also-mine", 5000, "USD"));
        send(UUID.randomUUID().toString(),
                withdrawalPayload(wrongCurrencyClearingTransactionId, "acct-a", "external-clearing-usd", 5000, "USD"));

        drainQueue();

        assertThat(withdrawalRepository.findBySourceTransactionId(ownAccountsTransactionId)).isEmpty();
        assertThat(withdrawalRepository.findBySourceTransactionId(wrongCurrencyClearingTransactionId)).isEmpty();
        assertThat(counter("gateway_sim.withdrawal.ignored_non_clearing") - before).isEqualTo(2.0);
    }

    @Test
    void malformedAndHeaderlessEventsAreRejectedWithoutRequeueAndCounted() {
        double malformedBefore = counter("gateway_sim.rabbitmq.malformed_event");
        double missingIdBefore = counter("gateway_sim.rabbitmq.missing_event_id");
        UUID unsupportedCurrencyTransactionId = UUID.randomUUID();
        UUID headerlessTransactionId = UUID.randomUUID();

        send(UUID.randomUUID().toString(), "this is not json");
        send(UUID.randomUUID().toString(), "{\"transactionType\":\"WITHDRAWAL_EXTERNAL\",\"transactionId\":\"not-a-uuid\"}");
        send(UUID.randomUUID().toString(),
                withdrawalPayload(unsupportedCurrencyTransactionId, "acct-a", "external-clearing-JPY", 5000, "JPY"));
        send(null, withdrawalPayload(headerlessTransactionId, "acct-a", "external-clearing-USD", 5000, "USD"));

        // If any of these were requeued (instead of rejected) they would block the marker forever.
        drainQueue();

        assertThat(counter("gateway_sim.rabbitmq.malformed_event") - malformedBefore).isEqualTo(3.0);
        assertThat(counter("gateway_sim.rabbitmq.missing_event_id") - missingIdBefore).isEqualTo(1.0);
        assertThat(withdrawalRepository.findBySourceTransactionId(unsupportedCurrencyTransactionId)).isEmpty();
        assertThat(withdrawalRepository.findBySourceTransactionId(headerlessTransactionId)).isEmpty();
    }

    @Test
    void redeliveringSameWithdrawalExternalEventTwiceCreatesExactlyOneRow() {
        String outboxEventId = UUID.randomUUID().toString();
        UUID transactionId = UUID.randomUUID();
        Message message = buildMessage(outboxEventId,
                withdrawalPayload(transactionId, "acct-dup-source", "external-clearing-USD", 8000, "USD"));
        double redeliveriesBefore = counter("gateway_sim.rabbitmq.redelivery");

        rabbitTemplate.send(MessagingConstants.LEDGER_EXCHANGE,
                MessagingConstants.TRANSACTION_POSTED_ROUTING_KEY, message);

        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(withdrawalRepository.findBySourceTransactionId(transactionId)).isPresent());

        // Simulate a redelivery: resend the same message (same outboxEventId) again.
        rabbitTemplate.send(MessagingConstants.LEDGER_EXCHANGE,
                MessagingConstants.TRANSACTION_POSTED_ROUTING_KEY, message);

        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(counter("gateway_sim.rabbitmq.redelivery") - redeliveriesBefore).isGreaterThanOrEqualTo(1.0));

        long matchingRows = withdrawalRepository.findAll().stream()
                .filter(w -> w.getSourceTransactionId().equals(transactionId))
                .count();
        assertThat(matchingRows).isEqualTo(1);
    }

    /**
     * H9: if writing the withdrawal fails, the dedup row must roll back with it and the message
     * must be requeued -- otherwise the redelivery is mistaken for a duplicate and the customer's
     * debit is never tracked (or refunded).
     */
    @Test
    void aFailedWithdrawalInsertRollsBackTheDedupRowAndTheRedeliveryIsProcessed() {
        String outboxEventId = UUID.randomUUID().toString();
        UUID transactionId = UUID.randomUUID();
        double failuresBefore = counter("gateway_sim.withdrawal.consume_failure");

        jdbcTemplate.execute("ALTER TABLE external_withdrawals ADD CONSTRAINT test_block_poison "
                + "CHECK (account_ref <> 'acct-poison')");
        try {
            send(outboxEventId, withdrawalPayload(transactionId, "acct-poison", "external-clearing-USD", 4200, "USD"));

            await().atMost(10, TimeUnit.SECONDS).untilAsserted(() ->
                    assertThat(counter("gateway_sim.withdrawal.consume_failure") - failuresBefore)
                            .isGreaterThanOrEqualTo(1.0));
            assertThat(processedEventRows(outboxEventId)).isZero();
            assertThat(withdrawalRepository.findBySourceTransactionId(transactionId)).isEmpty();
        } finally {
            jdbcTemplate.execute("ALTER TABLE external_withdrawals DROP CONSTRAINT IF EXISTS test_block_poison");
        }

        // The message was requeued, so once the fault is gone it is applied exactly once.
        await().atMost(15, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(withdrawalRepository.findBySourceTransactionId(transactionId)).isPresent());
        assertThat(processedEventRows(outboxEventId)).isEqualTo(1);
    }
}
