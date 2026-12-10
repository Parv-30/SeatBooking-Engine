package dev.seatflow.booking;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.seatflow.booking.testsupport.BookingStack;
import dev.seatflow.booking.testsupport.CheckoutHarness;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** RFC 0002 F22: with the broker away the outbox grows and the sweeps go on; delivery resumes when it is back. */
@Testcontainers
class KafkaOutageIT {

    @Container
    static final PostgreSQLContainer POSTGRES = BookingStack.postgres();
    @Container
    static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:3.8.0");

    private static CheckoutHarness h;

    @BeforeAll
    static void start() throws Exception {
        try (Admin admin = Admin.create(Map.of("bootstrap.servers", KAFKA.getBootstrapServers()))) {
            admin.createTopics(List.of(new NewTopic("booking.events", 1, (short) 1))).all().get();
        }
        h = CheckoutHarness.start(POSTGRES, "--KAFKA_BROKERS=" + KAFKA.getBootstrapServers(),
                "--seatflow.outbox.relay.enabled=true");
    }

    @AfterAll
    static void stop() throws Exception {
        h.close();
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

    private static int unpublished() {
        return h.jdbc.queryForObject("SELECT count(*) FROM outbox WHERE published_at IS NULL", Integer.class);
    }

    private static Set<String> delivered() throws Exception {
        Map<String, Object> config = Map.of("bootstrap.servers", KAFKA.getBootstrapServers());
        Set<String> ids = new HashSet<>();
        try (var consumer = new KafkaConsumer<>(config, new StringDeserializer(), new StringDeserializer())) {
            TopicPartition partition = new TopicPartition("booking.events", 0);
            consumer.assign(List.of(partition));
            consumer.seekToBeginning(List.of(partition));
            long end = consumer.endOffsets(List.of(partition)).get(partition);
            List<String> values = new ArrayList<>();
            while (consumer.position(partition) < end) {
                consumer.poll(Duration.ofMillis(200)).forEach(r -> values.add(r.value()));
            }
            for (String value : values) {
                ids.add(new ObjectMapper().readTree(value).path("eventId").asText());
            }
        }
        return ids;
    }

    @Test
    void theOutboxGrowsTheSweepsGoOnAndDeliveryResumes() throws Exception {
        UUID unpaid = h.awaitingPayment("hold-ko-unpaid", "A1", "A2");
        UUID slow = h.paying("hold-ko-flag", "A1", "A2");
        UUID lost = h.paying("hold-ko-lost", "B1", "B2");
        await("the relay", Duration.ofSeconds(60), () -> unpublished() == 0);

        var docker = KAFKA.getDockerClient();
        docker.pauseContainerCmd(KAFKA.getContainerId()).exec();
        try {
            h.reservedUntilIn(unpaid, "-31 seconds");
            h.reservedUntilIn(slow, "30 seconds");
            h.requestedAgo(lost, "61 seconds");
            h.payment.report(lost, "SETTLED", h.amount(lost)).put("ledgerTransactionId", UUID.randomUUID().toString());

            h.deadlines().tick();
            h.missingEvents().tick();
            h.sweepUntilQuiet(5);

            assertThat(h.status(unpaid)).isEqualTo("EXPIRED");
            assertThat(h.status(slow)).isEqualTo("PAYMENT_UNKNOWN");
            assertThat(h.status(lost)).isEqualTo("CONFIRMED");
            assertThat(unpublished()).as("kept in the outbox").isGreaterThanOrEqualTo(4);
        } finally {
            docker.unpauseContainerCmd(KAFKA.getContainerId()).exec();
        }

        await("delivery after recovery", Duration.ofSeconds(120), () -> unpublished() == 0);
        assertThat(delivered()).containsAll(h.jdbc.queryForList("SELECT event_id::text FROM outbox", String.class));
    }
}
