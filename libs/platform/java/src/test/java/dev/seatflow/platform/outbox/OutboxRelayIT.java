package dev.seatflow.platform.outbox;

import static dev.seatflow.platform.testsupport.MessagingSupport.header;
import static dev.seatflow.platform.testsupport.MessagingSupport.read;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.seatflow.events.Actor;
import dev.seatflow.events.EnvelopeValidator;
import dev.seatflow.platform.testsupport.MessagingSupport;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;

class OutboxRelayIT {

    private static final PostgreSQLContainer POSTGRES = MessagingSupport.postgres();
    private static final KafkaContainer KAFKA = MessagingSupport.kafka();
    private static ConfigurableApplicationContext app;
    private static JdbcTemplate jdbc;
    private static PlatformTransactionManager transactions;

    private final List<Producer<String, byte[]>> producers = new ArrayList<>();
    private String topic;

    @BeforeAll
    static void start() {
        POSTGRES.start();
        KAFKA.start();
        MessagingSupport.createSchema(POSTGRES);
        app = MessagingSupport.start(POSTGRES, List.of(),
                "spring.kafka.bootstrap-servers=" + KAFKA.getBootstrapServers(),
                "seatflow.outbox.relay.enabled=false");
        jdbc = app.getBean(JdbcTemplate.class);
        transactions = app.getBean(PlatformTransactionManager.class);
    }

    @AfterAll
    static void stop() {
        app.close();
        KAFKA.stop();
        POSTGRES.stop();
    }

    @BeforeEach
    void clean() {
        MessagingSupport.truncate(jdbc);
        topic = "relay-" + UUID.randomUUID();
    }

    @AfterEach
    void closeProducers() {
        producers.forEach(p -> p.close(Duration.ofSeconds(1)));
    }

    private OutboxRelay relay(String bootstrap) {
        Producer<String, byte[]> producer = ReliableProducers.create(
                Map.of(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrap));
        producers.add(producer);
        return new OutboxRelay(jdbc, transactions, producer);
    }

    private OutboxRelay relay() {
        return relay(KAFKA.getBootstrapServers());
    }

    private UUID write(ConfigurableApplicationContext context, String key) {
        var tx = new TransactionTemplate(context.getBean(PlatformTransactionManager.class));
        return tx.execute(status -> context.getBean(OutboxWriter.class).add(
                new EventDraft("BookingConfirmed", key, new Actor("system", "system"), null,
                        "{\"bookingId\":\"" + key + "\"}"), topic, key));
    }

    private static long unpublished() {
        return jdbc.queryForObject("SELECT count(*) FROM outbox WHERE published_at IS NULL", Long.class);
    }

    private static List<String> eventIds(List<ConsumerRecord<String, byte[]>> records) {
        return records.stream().map(r -> header(r, "eventId")).toList();
    }

    /** RFC 0002 X10: the row was committed and the relay never ran; a new relay publishes it. */
    @Test
    void crashBeforePublish() {
        UUID id = write(app, "bk-x10");
        assertThat(unpublished()).isEqualTo(1);

        assertThat(relay().runOnce()).isEqualTo(1);

        assertThat(unpublished()).isZero();
        var records = read(KAFKA.getBootstrapServers(), topic, 1, Duration.ofSeconds(20));
        assertThat(records).hasSize(1);
        assertThat(records.get(0).key()).isEqualTo("bk-x10");
        assertThat(header(records.get(0), "eventId")).isEqualTo(id.toString());
        var envelope = EnvelopeValidator.parse(new String(records.get(0).value(), StandardCharsets.UTF_8));
        assertThat(envelope.eventId()).isEqualTo(id.toString());
        assertThat(relay().runOnce()).isZero();
    }

    @Test
    void aFailureBetweenAckAndMarkRedeliversTheSameEventId() {
        UUID id = write(app, "bk-redeliver");
        OutboxRelay failing = relay();
        failing.afterProduce(() -> {
            throw new IllegalStateException("crash after ack");
        });
        assertThatThrownBy(failing::runOnce).hasMessageContaining("crash after ack");
        assertThat(unpublished()).isEqualTo(1);

        assertThat(relay().runOnce()).isEqualTo(1);

        var records = read(KAFKA.getBootstrapServers(), topic, 2, Duration.ofSeconds(20));
        assertThat(eventIds(records)).containsExactly(id.toString(), id.toString());
    }

    @Test
    void twoRelaysNeverPublishOneRowConcurrently() throws Exception {
        for (int i = 0; i < 5; i++) {
            write(app, "bk-two-" + i);
        }
        var produced = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        OutboxRelay first = relay();
        first.afterProduce(() -> {
            produced.countDown();
            try {
                release.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        try (var pool = Executors.newSingleThreadExecutor()) {
            var running = pool.submit(first::runOnce);
            assertThat(produced.await(30, TimeUnit.SECONDS)).isTrue();
            // The first relay still holds its row locks: the second one skips them.
            assertThat(relay().runOnce()).isZero();
            release.countDown();
            assertThat(running.get(30, TimeUnit.SECONDS)).isEqualTo(5);
        }
        assertThat(eventIds(read(KAFKA.getBootstrapServers(), topic, 5, Duration.ofSeconds(20))))
                .hasSize(5).doesNotHaveDuplicates();
    }

    @Test
    void publishesInBatchesOf200() {
        for (int i = 0; i < 203; i++) {
            write(app, "bk-batch-" + i);
        }
        OutboxRelay relay = relay();
        assertThat(relay.runOnce()).isEqualTo(200);
        assertThat(relay.runOnce()).isEqualTo(3);
    }

    @Test
    void withTheBrokerDownNothingIsMarkedAndTheCallIsBounded() {
        for (int i = 0; i < 50; i++) {
            write(app, "bk-down-" + i);
        }
        OutboxRelay relay = relay("127.0.0.1:1");
        long start = System.nanoTime();
        assertThatThrownBy(relay::runOnce).isInstanceOf(OutboxRelay.PublishException.class);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(20));
        assertThat(unpublished()).isEqualTo(50);
    }

    @Test
    void theApplicationRunsTheRelayAndStopsItCleanly() {
        ConfigurableApplicationContext running = MessagingSupport.start(POSTGRES, List.of(),
                "spring.kafka.bootstrap-servers=" + KAFKA.getBootstrapServers());
        OutboxRelay relay = running.getBean(OutboxRelay.class);
        try {
            assertThat(relay.isRunning()).isTrue();
            UUID id = write(running, "bk-live");
            MessagingSupport.await("the relay to publish", Duration.ofSeconds(20), () -> unpublished() == 0);
            assertThat(eventIds(read(KAFKA.getBootstrapServers(), topic, 1, Duration.ofSeconds(20))))
                    .containsExactly(id.toString());
        } finally {
            long start = System.nanoTime();
            running.close();
            assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(15));
        }
        assertThat(relay.isRunning()).isFalse();
    }
}
