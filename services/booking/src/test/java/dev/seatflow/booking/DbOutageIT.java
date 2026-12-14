package dev.seatflow.booking;

import static org.assertj.core.api.Assertions.assertThat;

import dev.seatflow.booking.testsupport.BookingStack;
import dev.seatflow.booking.testsupport.CheckoutHarness;
import dev.seatflow.booking.testsupport.Events;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.ByteArraySerializer;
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

/**
 * RFC 0002 F23 for Booking: with its Postgres gone, requests get 503, no consumer offset is committed and nothing is
 * dead-lettered; after recovery everything is processed. The database is frozen (paused), so its port stays.
 */
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class DbOutageIT {

    @Container
    static final PostgreSQLContainer POSTGRES = BookingStack.postgres();
    @Container
    static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:3.8.0");

    private static CheckoutHarness h;

    @BeforeAll
    static void start() throws Exception {
        try (Admin admin = admin()) {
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
                "--spring.datasource.hikari.connection-timeout=3000",
                "--spring.datasource.hikari.validation-timeout=1000",
                "--seatflow.inbox.retry.initial-interval=100ms", "--seatflow.inbox.retry.max-interval=500ms");
    }

    @AfterAll
    static void stop() throws Exception {
        h.close();
    }

    private static Admin admin() {
        return Admin.create(Map.of("bootstrap.servers", KAFKA.getBootstrapServers()));
    }

    private static void publish(ConsumerRecord<String, byte[]> event) throws Exception {
        try (var producer = new KafkaProducer<>(Map.of("bootstrap.servers", KAFKA.getBootstrapServers()),
                new StringSerializer(), new ByteArraySerializer())) {
            producer.send(new ProducerRecord<>(event.topic(), event.key(), event.value())).get();
        }
    }

    private static long committed(String group, String topic) {
        try (Admin admin = admin()) {
            var offsets = admin.listConsumerGroupOffsets(group).partitionsToOffsetAndMetadata().get();
            var offset = offsets.get(new TopicPartition(topic, 0));
            return offset == null ? 0 : offset.offset();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static long end(String topic) {
        try (Admin admin = admin()) {
            TopicPartition partition = new TopicPartition(topic, 0);
            return admin.listOffsets(Map.of(partition, org.apache.kafka.clients.admin.OffsetSpec.latest()))
                    .partitionResult(partition).get().offset();
        } catch (Exception e) {
            throw new IllegalStateException(e);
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

    @Test
    void requestsGet503AndNoOffsetIsCommittedUntilTheDatabaseIsBack(CapturedOutput output) throws Exception {
        UUID first = h.paying("hold-out-first", "A1", "A2");
        UUID second = h.paying("hold-out-second", "B1", "B2");
        publish(Events.settled(first, h.paymentId(first), h.amount(first), false));
        await("B6", Duration.ofSeconds(60), () -> h.status(first).equals("CONFIRMING_SEATS"));
        await("the offset of the first", Duration.ofSeconds(60),
                () -> committed("booking-service-payment", "payment.events") == 1);
        var event = Events.settled(second, h.paymentId(second), h.amount(second), false);
        var unpaid = h.awaitingPayment("hold-out-unpaid", "B3");
        h.reservedUntilIn(unpaid, "-31 seconds");
        String token = BookingStack.token(CheckoutHarness.USER, "customer");

        var docker = POSTGRES.getDockerClient();
        docker.pauseContainerCmd(POSTGRES.getContainerId()).exec();
        try {
            publish(event);

            BookingStack.Reply read = BookingStack.call(h.app, "GET", "/v1/bookings/" + first, token, null, null);
            assertThat(read.status()).as(read.body()).isEqualTo(503);
            assertThat(read.body()).contains("DB_UNAVAILABLE");
            assertThat(h.pay(CheckoutHarness.USER, unpaid, "tok_0123456789abcdef").status()).isEqualTo(503);
            // the sweeps give up for this tick without throwing
            assertThat(h.deadlines().tick()).isZero();
            assertThat(h.missingEvents().tick()).isZero();
            await("a stalled consumer", Duration.ofSeconds(150), () -> output.getAll().contains("consumer stalled"));
            assertThat(committed("booking-service-payment", "payment.events")).as("not committed").isEqualTo(1);
            assertThat(end("booking-service-payment.dlq")).isZero();
        } finally {
            docker.unpauseContainerCmd(POSTGRES.getContainerId()).exec();
        }

        await("processing after recovery", Duration.ofSeconds(90), () -> h.status(second).equals("CONFIRMING_SEATS"));
        await("its offset", Duration.ofSeconds(60), () -> committed("booking-service-payment", "payment.events") == 2);
        assertThat(end("booking-service-payment.dlq")).isZero();
        h.deadlines().tick();
        assertThat(h.status(unpaid)).isEqualTo("EXPIRED");
    }
}
