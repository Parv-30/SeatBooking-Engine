package dev.seatflow.payment;

import static org.assertj.core.api.Assertions.assertThat;

import dev.seatflow.payment.testsupport.PaymentStack;
import dev.seatflow.payment.testsupport.WebhookFixture;
import dev.seatflow.payment.testsupport.WorkerFixture;
import dev.seatflow.payment.testsupport.Webhooks;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.admin.OffsetSpec;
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

/**
 * RFC 0002 F23 for Payment: with its Postgres gone, requests get 503, the webhook is not answered 200, no consumer
 * offset is committed and nothing is dead-lettered; after recovery everything is processed. The database is this test
 * run's own throwaway container, frozen (paused) so its port stays.
 */
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class DbOutageIT {

    @Container
    static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:3.8.0");

    private static final String GROUP = "payment-service-booking";
    private static WebhookFixture f;

    @BeforeAll
    static void start() throws Exception {
        try (Admin admin = admin()) {
            admin.createTopics(List.of(new NewTopic("booking.events", 1, (short) 1),
                    new NewTopic(GROUP + ".dlq", 1, (short) 1))).all().get();
        }
        f = new WebhookFixture("--KAFKA_BROKERS=" + KAFKA.getBootstrapServers(),
                "--spring.kafka.listener.auto-startup=true",
                "--spring.datasource.hikari.data-source-properties.socketTimeout=3",
                "--spring.datasource.hikari.connection-timeout=3000",
                "--spring.datasource.hikari.validation-timeout=1000",
                "--seatflow.inbox.retry.initial-interval=100ms", "--seatflow.inbox.retry.max-interval=500ms");
        f.w.park();
    }

    @AfterAll
    static void stop() {
        f.close();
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

    private static ConsumerRecord<String, byte[]> expired(UUID booking) {
        return PaymentStack.bookingEvent("BookingExpired", UUID.randomUUID(), booking,
                "{\"bookingId\":\"" + booking + "\",\"showId\":\"show-1\",\"reason\":\"UNPAID_EXPIRY\"}");
    }

    private static long committed() {
        try (Admin admin = admin()) {
            var offset = admin.listConsumerGroupOffsets(GROUP).partitionsToOffsetAndMetadata().get()
                    .get(new TopicPartition("booking.events", 0));
            return offset == null ? 0 : offset.offset();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static long deadLettered() {
        try (Admin admin = admin()) {
            TopicPartition partition = new TopicPartition(GROUP + ".dlq", 0);
            return admin.listOffsets(Map.of(partition, OffsetSpec.latest())).partitionResult(partition).get().offset();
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
    void nothingIsAcknowledgedUntilTheDatabaseIsBack(CapturedOutput output) throws Exception {
        UUID first = f.w.initiated();
        UUID second = f.w.initiated();
        publish(expired(f.w.bookingOf(first)));
        await("the first event", Duration.ofSeconds(60), () -> f.w.status(first).equals("FAILED"));
        await("its offset", Duration.ofSeconds(60), () -> committed() == 1);
        UUID paid = f.pending();
        UUID webhookId = UUID.randomUUID();
        UUID paidBooking = f.w.bookingOf(paid);
        String webhook = Webhooks.succeeded(webhookId, paidBooking, WorkerFixture.AMOUNT);
        ConsumerRecord<String, byte[]> event = expired(f.w.bookingOf(second));
        String token = PaymentStack.token("seatflow-booking", "service");

        var docker = PaymentStack.POSTGRES.getDockerClient();
        docker.pauseContainerCmd(PaymentStack.POSTGRES.getContainerId()).exec();
        try {
            publish(event);

            Webhooks.Reply refused = Webhooks.deliver(f.w.app, webhook);
            assertThat(refused.status()).as(refused.body()).isEqualTo(503);
            PaymentStack.Reply read = PaymentStack.call(f.w.app, "GET",
                    "/internal/v1/payments/by-booking/" + paidBooking, token, null, null);
            assertThat(read.status()).as(read.body()).isEqualTo(503);
            await("a stalled consumer", Duration.ofSeconds(150), () -> output.getAll().contains("consumer stalled"));
            assertThat(committed()).as("not committed").isEqualTo(1);
            assertThat(deadLettered()).isZero();
        } finally {
            docker.unpauseContainerCmd(PaymentStack.POSTGRES.getContainerId()).exec();
        }

        await("processing after recovery", Duration.ofSeconds(90), () -> f.w.status(second).equals("FAILED"));
        await("its offset", Duration.ofSeconds(60), () -> committed() == 2);
        assertThat(deadLettered()).isZero();
        // the provider redelivers what was refused
        assertThat(Webhooks.deliver(f.w.app, webhook).status()).isEqualTo(200);
        assertThat(f.w.status(paid)).isEqualTo("SETTLED");
        assertThat(f.inbox(webhookId)).isEqualTo(1);
        assertThat(f.w.events("PaymentSettled", paid)).isEqualTo(1);
    }
}
