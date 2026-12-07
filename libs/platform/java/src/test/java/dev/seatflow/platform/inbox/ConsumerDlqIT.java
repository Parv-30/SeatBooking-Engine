package dev.seatflow.platform.inbox;

import static dev.seatflow.platform.testsupport.MessagingSupport.await;
import static dev.seatflow.platform.testsupport.MessagingSupport.header;
import static org.assertj.core.api.Assertions.assertThat;

import dev.seatflow.platform.testsupport.MessagingSupport;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.admin.OffsetSpec;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.annotation.KafkaListener;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** RFC 0002 section 10 and M4, with a real listener, broker and database. */
class ConsumerDlqIT {

    private static final String GROUP = "booking-service-test";
    private static final String TOPIC = "dlq-it.events";
    private static final String DLQ = GROUP + ".dlq";

    private static final PostgreSQLContainer POSTGRES = MessagingSupport.postgres();
    private static final KafkaContainer KAFKA = MessagingSupport.kafka();
    private static ConfigurableApplicationContext app;
    private static JdbcTemplate jdbc;

    /** A consumer as a service would write it. The booking id chooses the failure. */
    static class Listener {
        final Map<String, Integer> attempts = new ConcurrentHashMap<>();
        final Map<String, String> correlationIds = new ConcurrentHashMap<>();
        private final InboxGuard inbox;
        private final JdbcTemplate jdbc;

        Listener(InboxGuard inbox, JdbcTemplate jdbc) {
            this.inbox = inbox;
            this.jdbc = jdbc;
        }

        @KafkaListener(topics = TOPIC, groupId = GROUP)
        void on(ConsumerRecord<String, byte[]> record) {
            int attempt = attempts.merge(record.key(), 1, Integer::sum);
            InboundEvent event = EventReader.read(record.value(), Set.of("BookingConfirmed")).orElseThrow();
            String bookingId = event.envelope().payload().get("bookingId").asText();
            correlationIds.put(bookingId, String.valueOf(MDC.get("correlationId")));
            if (bookingId.startsWith("impossible")) {
                throw new ImpossibleEventException("cannot happen in this state");
            }
            // Fatal by default in Spring Kafka; here it is just another failure to retry.
            if (bookingId.startsWith("bug") && attempt <= 5) {
                throw new ClassCastException("bug");
            }
            inbox.once(GROUP, event.eventId(),
                    () -> jdbc.update("INSERT INTO effect (event_id) VALUES (?)", event.eventId()));
        }
    }

    @BeforeAll
    static void start() throws Exception {
        POSTGRES.start();
        KAFKA.start();
        MessagingSupport.createSchema(POSTGRES);
        try (Admin admin = Admin.create(Map.of("bootstrap.servers", KAFKA.getBootstrapServers()))) {
            admin.createTopics(List.of(new NewTopic(TOPIC, 1, (short) 1), new NewTopic(DLQ, 1, (short) 1)))
                    .all().get();
        }
        app = MessagingSupport.start(POSTGRES, List.of(Listener.class),
                "spring.kafka.bootstrap-servers=" + KAFKA.getBootstrapServers(),
                "spring.kafka.consumer.auto-offset-reset=earliest",
                "seatflow.outbox.relay.enabled=false",
                "seatflow.inbox.retry.initial-interval=100ms",
                "seatflow.inbox.retry.max-interval=500ms",
                "seatflow.inbox.retry.impossible-interval=100ms");
        jdbc = app.getBean(JdbcTemplate.class);
        jdbc.execute("CREATE TABLE effect (event_id uuid NOT NULL)");
    }

    @AfterAll
    static void stop() {
        app.close();
        KAFKA.stop();
        POSTGRES.stop();
    }

    private static Listener listener() {
        return app.getBean(Listener.class);
    }

    private static void send(String key, String value) {
        try (var producer = new KafkaProducer<>(Map.of("bootstrap.servers", KAFKA.getBootstrapServers()),
                new StringSerializer(), new StringSerializer())) {
            producer.send(new ProducerRecord<>(TOPIC, key, value)).get();
        } catch (InterruptedException | ExecutionException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String good(UUID id, String bookingId) {
        return EventReaderTest.event(id.toString(), "BookingConfirmed", 1, "{\"bookingId\":\"" + bookingId + "\"}");
    }

    private static long effects(UUID id) {
        return jdbc.queryForObject("SELECT count(*) FROM effect WHERE event_id = ?", Long.class, id);
    }

    private static List<ConsumerRecord<String, byte[]>> deadLetters(String key, Duration wait) {
        long deadline = System.nanoTime() + wait.toNanos();
        while (true) {
            var found = MessagingSupport.read(KAFKA.getBootstrapServers(), DLQ, Integer.MAX_VALUE,
                            Duration.ofSeconds(1))
                    .stream().filter(r -> key.equals(r.key())).toList();
            if (!found.isEmpty() || System.nanoTime() > deadline) {
                return found;
            }
        }
    }

    /** A message processed after another one proves the partition moved on. */
    private static void awaitProgress() {
        UUID id = UUID.randomUUID();
        send("progress-" + id, good(id, "ok"));
        await("a later message to be processed", Duration.ofSeconds(30), () -> effects(id) == 1);
    }

    private static void assertDeadLettered(String key, String value, int attempts) {
        var letters = deadLetters(key, Duration.ofSeconds(30));
        assertThat(letters).hasSize(1);
        assertThat(new String(letters.get(0).value(), StandardCharsets.UTF_8)).isEqualTo(value);
        // Exception messages and stack traces can quote the payload, so they are not copied.
        assertThat(letters.get(0).headers()).extracting(h -> h.key())
                .doesNotContain("kafka_dlt-exception-message", "kafka_dlt-exception-stacktrace");
        // Committed past the dead-lettered record, with nothing processed after it.
        await("the offset to be committed", Duration.ofSeconds(30), () -> committed() == endOffset());
        awaitProgress();
        assertThat(listener().attempts.get(key)).isEqualTo(attempts);
    }

    private static long committed() {
        try (Admin admin = Admin.create(Map.of("bootstrap.servers", KAFKA.getBootstrapServers()))) {
            var offset = admin.listConsumerGroupOffsets(GROUP).partitionsToOffsetAndMetadata().get()
                    .get(new TopicPartition(TOPIC, 0));
            return offset == null ? -1 : offset.offset();
        } catch (InterruptedException | ExecutionException e) {
            throw new IllegalStateException(e);
        }
    }

    private static long endOffset() {
        try (Admin admin = Admin.create(Map.of("bootstrap.servers", KAFKA.getBootstrapServers()))) {
            var partition = new TopicPartition(TOPIC, 0);
            return admin.listOffsets(Map.of(partition, OffsetSpec.latest())).all().get().get(partition).offset();
        } catch (InterruptedException | ExecutionException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void aGoodEventIsProcessedOnceAndCarriesItsCorrelationId() {
        UUID id = UUID.randomUUID();
        send("good", good(id, "ok-good"));
        send("good", good(id, "ok-good"));
        awaitProgress();
        assertThat(effects(id)).isEqualTo(1);
        assertThat(listener().correlationIds).containsEntry("ok-good", "corr-1");
    }

    @Test
    void aPoisonMessageIsDeadLetteredWithItsEventId() {
        UUID id = UUID.randomUUID();
        String poison = good(id, "bk").replace("\"producer\":\"booking-service\",", "");
        send("poison", poison);
        assertDeadLettered("poison", poison, 1);
        assertThat(header(deadLetters("poison", Duration.ZERO).get(0), "eventId")).isEqualTo(id.toString());
    }

    @Test
    void anUnparsableEventIdIsDeadLetteredWithoutRetry() {
        String value = EventReaderTest.event("not-a-uuid", "BookingConfirmed", 1, "{\"bookingId\":\"bk\"}");
        send("bad-id", value);
        assertDeadLettered("bad-id", value, 1);
    }

    @Test
    void anUnknownVersionIsDeadLetteredWithoutRetry() {
        String value = EventReaderTest.event(
                UUID.randomUUID().toString(), "BookingConfirmed", 9, "{\"bookingId\":\"bk\"}");
        send("version", value);
        assertDeadLettered("version", value, 1);
    }

    @Test
    void anImpossibleEventGetsThreeAttempts() {
        String value = good(UUID.randomUUID(), "impossible-1");
        send("impossible", value);
        assertDeadLettered("impossible", value, 3);
    }

    @Test
    void anUnclassifiedErrorIsRetriedNotDeadLettered() {
        UUID id = UUID.randomUUID();
        send("bug", good(id, "bug-1"));
        await("the retried message to succeed", Duration.ofSeconds(30), () -> effects(id) == 1);
        assertThat(listener().attempts.get("bug")).isEqualTo(6);
        assertThat(deadLetters("bug", Duration.ZERO)).isEmpty();
    }

    @Test
    void anOutageLongerThanAnyRetryCountNeverDeadLettersAndRecovers() {
        awaitProgress();
        UUID id = UUID.randomUUID();
        var docker = POSTGRES.getDockerClient();
        docker.pauseContainerCmd(POSTGRES.getContainerId()).exec();
        try {
            send("outage", good(id, "ok-outage"));
            await("many failed attempts", Duration.ofSeconds(90),
                    () -> listener().attempts.getOrDefault("outage", 0) >= 6);
            assertThat(deadLetters("outage", Duration.ZERO)).isEmpty();
        } finally {
            docker.unpauseContainerCmd(POSTGRES.getContainerId()).exec();
        }
        await("processing after recovery", Duration.ofSeconds(60), () -> effects(id) == 1);
        assertThat(deadLetters("outage", Duration.ZERO)).isEmpty();
    }
}
