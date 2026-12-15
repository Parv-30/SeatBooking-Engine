package dev.seatflow.booking;

import static org.assertj.core.api.Assertions.assertThat;

import dev.seatflow.booking.testsupport.BookingStack;
import dev.seatflow.booking.testsupport.CheckoutHarness;
import dev.seatflow.booking.testsupport.Events;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** RFC 0002 M4 with the real listeners, broker and database: group wiring, dead letters, and a database outage. */
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class ConsumerDlqIT {

    @Container
    static final PostgreSQLContainer POSTGRES = BookingStack.postgres();
    @Container
    static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:3.8.0");

    private static CheckoutHarness h;

    @BeforeAll
    static void start() throws Exception {
        try (Admin admin = Admin.create(Map.of("bootstrap.servers", KAFKA.getBootstrapServers()))) {
            List<NewTopic> topics = new ArrayList<>();
            for (String topic : List.of("payment.events", "seat.events", "booking-service-payment.dlq",
                    "booking-service-seat.dlq",
                    "catalog.events", "booking-service-catalog.dlq")) {
                topics.add(new NewTopic(topic, 1, (short) 1));
            }
            admin.createTopics(topics).all().get();
        }
        h = CheckoutHarness.start(POSTGRES, "--KAFKA_BROKERS=" + KAFKA.getBootstrapServers(),
                "--spring.kafka.listener.auto-startup=true",
                "--spring.datasource.hikari.data-source-properties.socketTimeout=3",
                "--seatflow.inbox.retry.initial-interval=100ms", "--seatflow.inbox.retry.max-interval=500ms",
                "--seatflow.inbox.retry.impossible-interval=100ms");
    }

    @AfterAll
    static void stop() throws Exception {
        h.close();
    }

    private static void publish(String topic, String key, byte[] value) throws Exception {
        try (var producer = new KafkaProducer<>(Map.of("bootstrap.servers", KAFKA.getBootstrapServers()),
                new StringSerializer(), new ByteArraySerializer())) {
            producer.send(new ProducerRecord<>(topic, key, value)).get();
        }
    }

    private static void publish(ConsumerRecord<String, byte[]> event) throws Exception {
        publish(event.topic(), event.key(), event.value());
    }

    private static List<ConsumerRecord<String, byte[]>> read(String topic) {
        Map<String, Object> config = Map.of("bootstrap.servers", KAFKA.getBootstrapServers());
        try (var consumer = new KafkaConsumer<>(config, new StringDeserializer(), new ByteArrayDeserializer())) {
            TopicPartition partition = new TopicPartition(topic, 0);
            consumer.assign(List.of(partition));
            consumer.seekToBeginning(List.of(partition));
            long end = consumer.endOffsets(List.of(partition)).get(partition);
            List<ConsumerRecord<String, byte[]>> records = new ArrayList<>();
            while (consumer.position(partition) < end) {
                consumer.poll(Duration.ofMillis(200)).forEach(records::add);
            }
            return records;
        }
    }

    private static void await(String what, Duration timeout, BooleanSupplier done) throws InterruptedException {
        long end = System.nanoTime() + timeout.toNanos();
        while (!done.getAsBoolean()) {
            if (System.nanoTime() > end) {
                throw new AssertionError("timed out waiting for " + what);
            }
            Thread.sleep(200);
        }
    }

    private static List<ConsumerRecord<String, byte[]>> deadLetters(String group, String key) {
        return read(group + ".dlq").stream().filter(r -> key.equals(r.key())).toList();
    }

    private static String eventId(ConsumerRecord<String, byte[]> record) {
        Header header = record.headers().lastHeader("eventId");
        return header == null ? null : new String(header.value(), StandardCharsets.UTF_8);
    }

    @Test
    void realListenersSettleAndConfirm() throws Exception {
        UUID id = h.paying("hold-kafka", "A1", "A2");

        publish(Events.settled(id, h.paymentId(id), h.amount(id), false));
        await("B6", Duration.ofSeconds(60), () -> h.status(id).equals("CONFIRMING_SEATS"));
        publish(Events.seatsConfirmed(id, h.versions(id)));
        await("B14", Duration.ofSeconds(60), () -> h.status(id).equals("CONFIRMED"));

        assertThat(h.tickets(id)).isEqualTo(2);
        assertThat(h.jdbc.queryForList("SELECT DISTINCT consumer FROM processed_event", String.class))
                .contains("booking-service-payment", "booking-service-seat");
        h.voidAllTickets();
    }

    @Test
    void theRealListenerRecordsACancelledShow() throws Exception {
        publish(Events.showCancelled(UUID.randomUUID(), "show-kafka"));

        await("cancelled_show", Duration.ofSeconds(60), () -> h.jdbc.queryForObject(
                "SELECT count(*) FROM cancelled_show WHERE show_id = 'show-kafka'", Integer.class) == 1);
        assertThat(h.jdbc.queryForList("SELECT DISTINCT consumer FROM processed_event", String.class))
                .contains("booking-service-catalog");
    }

    @Test
    void poisonGoesToTheDeadLetterTopicWithItsOriginalEventId() throws Exception {
        UUID eventId = UUID.randomUUID();
        UUID paymentId = UUID.randomUUID();
        // a PaymentSettled without its required fields
        var poison = Events.record("payment.events", eventId, "PaymentSettled", paymentId.toString(),
                Events.object().put("paymentId", paymentId.toString()));

        publish("payment.events", "poison", poison.value());

        await("the dead letter", Duration.ofSeconds(60),
                () -> !deadLetters("booking-service-payment", "poison").isEmpty());
        var letters = deadLetters("booking-service-payment", "poison");
        assertThat(letters).hasSize(1);
        assertThat(letters.get(0).value()).isEqualTo(poison.value());
        assertThat(eventId(letters.get(0))).isEqualTo(eventId.toString());
    }

    @Test
    void anEventForAnUnknownBookingIsDeadLetteredByItsGroup() throws Exception {
        var event = Events.seatsExpired(UUID.randomUUID(), Map.of("A1", 1L));

        publish("seat.events", "unknown-booking", event.value());

        await("the dead letter", Duration.ofSeconds(60),
                () -> !deadLetters("booking-service-seat", "unknown-booking").isEmpty());
        assertThat(deadLetters("booking-service-seat", "unknown-booking").get(0).value()).isEqualTo(event.value());
    }

    @Test
    void aStoppedDatabaseDoesNotDeadLetter(CapturedOutput output) throws Exception {
        UUID id = h.paying("hold-db-outage", "B1", "B2");
        var event = Events.settled(id, h.paymentId(id), h.amount(id), false);
        var docker = POSTGRES.getDockerClient();
        docker.pauseContainerCmd(POSTGRES.getContainerId()).exec();
        try {
            publish("payment.events", "outage", event.value());
            // five failed attempts, more than a dead letter ever takes
            await("a stalled consumer", Duration.ofSeconds(150), () -> output.getAll().contains("consumer stalled"));
            assertThat(deadLetters("booking-service-payment", "outage")).isEmpty();
        } finally {
            docker.unpauseContainerCmd(POSTGRES.getContainerId()).exec();
        }

        await("processing after recovery", Duration.ofSeconds(90), () -> h.status(id).equals("CONFIRMING_SEATS"));
        assertThat(deadLetters("booking-service-payment", "outage")).isEmpty();
    }
}
