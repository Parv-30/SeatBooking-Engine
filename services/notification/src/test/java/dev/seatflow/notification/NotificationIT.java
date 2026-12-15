package dev.seatflow.notification;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

/**
 * The real application with a real Postgres, broker and MailHog. Booking and the token endpoint are stubs, and SMTP
 * goes through a local forwarder that the test can cut.
 */
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class NotificationIT {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String PASSWORD = "it-only-password";
    private static final String ADDRESS = "alice@example.test";
    private static final String NAME = "Alice Example";
    private static final String TOKEN = "v1.6f1c3a2e-8d4b-4c19-9a77-2b5e0f9d1c34.k2026a." + "Ab-_".repeat(21) + "Cd";

    @Container
    static final PostgreSQLContainer POSTGRES = postgres();
    @Container
    static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:3.8.0");
    // the image Compose pins (deploy/compose/docker-compose.yml)
    @Container
    static final GenericContainer<?> MAILHOG = new GenericContainer<>(DockerImageName.parse(
            "mailhog/mailhog@sha256:8d76a3d4ffa32a3661311944007a415332c4bb855657f4f6c57996405c009bea"))
            .withExposedPorts(1025, 8025);

    private static ConfigurableApplicationContext app;
    private static JdbcTemplate jdbc;
    private static Forwarder smtp;
    private static HttpServer booking;
    private static final Map<String, String> STATUS = new ConcurrentHashMap<>();
    private static final Map<String, String> EMAIL = new ConcurrentHashMap<>();
    private static final Set<String> CANCELLED_SHOWS = ConcurrentHashMap.newKeySet(); // booking ids
    private static final List<String> AUTHORIZATIONS = new CopyOnWriteArrayList<>();
    private static final AtomicInteger CONTEXT_FAILURES = new AtomicInteger();

    @BeforeAll
    static void start() throws Exception {
        try (Admin admin = admin()) {
            admin.createTopics(List.of(new NewTopic("booking.events", 1, (short) 1),
                    new NewTopic("payment.events", 1, (short) 1),
                    new NewTopic("notification-service.dlq", 1, (short) 1))).all().get();
        }
        smtp = new Forwarder(MAILHOG.getHost(), MAILHOG.getMappedPort(1025));
        booking = stubBooking();
        String database = "jdbc:postgresql://" + POSTGRES.getHost() + ":" + POSTGRES.getMappedPort(5432)
                + "/" + POSTGRES.getDatabaseName();
        String stub = "http://127.0.0.1:" + booking.getAddress().getPort();
        app = new SpringApplicationBuilder(NotificationApplication.class).run(
                "--server.port=0",
                "--NOTIFICATION_DB_URL=" + database, "--NOTIFICATION_DB_PASSWORD=" + PASSWORD,
                "--NOTIFICATION_MIGRATE_DB_URL=" + database, "--NOTIFICATION_MIGRATE_DB_PASSWORD=" + PASSWORD,
                "--KAFKA_BROKERS=" + KAFKA.getBootstrapServers(),
                "--KEYCLOAK_ISSUER=http://127.0.0.1:1/realms/seatflow", "--KEYCLOAK_JWKS_URL=http://127.0.0.1:1/certs",
                "--SMTP_HOST=127.0.0.1", "--SMTP_PORT=" + smtp.port(),
                "--BOOKING_BASE_URL=" + stub,
                "--seatflow.security.client.token-url=" + stub + "/token",
                "--seatflow.security.client.client-id=seatflow-notification",
                "--seatflow.security.client.client-secret=it-only-secret",
                "--notification.send.interval-ms=100", "--notification.send.alert-after=2");
        jdbc = app.getBean(JdbcTemplate.class);
    }

    @AfterAll
    static void stop() throws Exception {
        app.close();
        booking.stop(0);
        smtp.close();
    }

    @BeforeEach
    void emptyTheMailbox() throws Exception {
        smtp.up = true;
        smtp.refuseRecipientsWith = 0;
        smtp.refusals.set(0);
        CONTEXT_FAILURES.set(0);
        mailhog("DELETE", "/api/v1/messages");
    }

    @Test
    void duplicateSendsOneMail(CapturedOutput output) throws Exception {
        UUID id = confirmedBooking();
        UUID eventId = UUID.randomUUID();
        publish("booking.events", eventId, "BookingConfirmed", id, payload(id));
        publish("booking.events", eventId, "BookingConfirmed", id, payload(id));
        publish("booking.events", UUID.randomUUID(), "BookingConfirmed", id, payload(id));

        await("the offsets to be committed", () -> committed("booking.events") == endOffset("booking.events"));
        await("the mail", () -> rows(id).equals(List.of("CONFIRMED:SENT")));
        settle();
        assertThat(messages()).hasSize(1);
        JsonNode mail = messages().get(0);
        assertThat(mail.path("Content").path("Headers").path("To").get(0).asText()).isEqualTo(ADDRESS);
        assertThat(mail.path("Content").path("Body").asText()).contains("ticket-A1.png");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM processed_event WHERE event_id IN (?)", Integer.class,
                eventId)).isEqualTo(1);
        assertThat(AUTHORIZATIONS).isNotEmpty().allMatch("Bearer it-service-token"::equals);
        assertThat(output.getAll()).contains("mail sent").doesNotContain(ADDRESS).doesNotContain(NAME)
                .doesNotContain(TOKEN).doesNotContain("it-service-token");
    }

    @Test
    void smtpDown(CapturedOutput output) throws Exception {
        smtp.up = false;
        UUID id = confirmedBooking();
        publish("booking.events", UUID.randomUUID(), "BookingConfirmed", id, payload(id));

        // the consumer is not held back by the mail: its offset moves while nothing can be sent
        await("the offset to be committed", () -> committed("booking.events") == endOffset("booking.events"));
        await("two failed attempts", () -> retries(id) >= 2);
        assertThat(rows(id)).containsExactly("CONFIRMED:PENDING");
        assertThat(messages()).isEmpty();
        assertThat(jdbc.queryForObject("SELECT next_retry_at > now() - interval '1 second' FROM notification "
                + "WHERE booking_id = ?", Boolean.class, id)).isTrue();
        assertThat(output.getAll()).contains("notification alert", "send_failing");

        smtp.up = true;
        await("the mail after recovery", () -> rows(id).equals(List.of("CONFIRMED:SENT")));
        assertThat(messages()).hasSize(1);
        assertThat(output.getAll()).doesNotContain(ADDRESS).doesNotContain(NAME).doesNotContain(TOKEN);
    }

    @Test
    void aBookingServiceFailureIsRetried() throws Exception {
        CONTEXT_FAILURES.set(2);
        UUID id = booking("FAILED_PAYMENT", ADDRESS);
        publish("booking.events", UUID.randomUUID(), "BookingFailed", id, payload(id));
        await("the mail", () -> rows(id).equals(List.of("FAILED:SENT")));
        assertThat(retries(id)).isEqualTo(2);
        assertThat(messages()).hasSize(1);
    }

    @Test
    void everyEventHasItsOwnKindAndAConfirmationNoLongerWantedIsNotSent() throws Exception {
        UUID id = booking("CANCELLED", ADDRESS);
        publish("booking.events", UUID.randomUUID(), "BookingConfirmed", id, payload(id));
        await("the skipped confirmation", () -> rows(id).equals(List.of("CONFIRMED:SENT")));
        assertThat(messages()).isEmpty();

        publish("booking.events", UUID.randomUUID(), "BookingFailed", id, payload(id));
        publish("booking.events", UUID.randomUUID(), "BookingExpired", id,
                payload(id).put("showId", "show-1").put("reason", "UNPAID_EXPIRY"));
        publish("booking.events", UUID.randomUUID(), "BookingCompensating", id, payload(id).put("showId", "show-1")
                .put("reason", "SEATS_EXPIRED").put("amountPaise", 25000).put("currency", "INR"));
        publish("booking.events", UUID.randomUUID(), "BookingCancelled", id, payload(id).put("showId", "show-1"));
        publish("booking.events", UUID.randomUUID(), "BookingRefunded", id, payload(id).put("refundedPaise", 25000));
        publishRefundSettled(id);
        // not a mail
        publish("booking.events", UUID.randomUUID(), "TicketsIssued", id, payload(id));

        await("all kinds", () -> rows(id).equals(List.of("CANCELLED:SENT", "COMPENSATING:SENT", "CONFIRMED:SENT",
                "EXPIRED:SENT", "FAILED:SENT", "REFUNDED:SENT", "REFUND_SETTLED:SENT")));
        assertThat(messages()).hasSize(6);
    }

    @Test
    void aConfirmationOfACancelledShowIsClosedUnsent() throws Exception {
        UUID id = booking("CONFIRMED", ADDRESS);
        CANCELLED_SHOWS.add(id.toString());
        publish("booking.events", UUID.randomUUID(), "BookingConfirmed", id, payload(id));
        await("the skipped confirmation", () -> rows(id).equals(List.of("CONFIRMED:SENT")));
        assertThat(messages()).isEmpty();
    }

    @Test
    void aCompensationRefundIsAnnouncedOnce() throws Exception {
        // REFUNDED, and COMPENSATING for a settlement Booking has not processed yet
        for (String status : List.of("REFUNDED", "COMPENSATING")) {
            mailhog("DELETE", "/api/v1/messages");
            UUID id = booking(status, ADDRESS);
            publishRefundSettled(id);
            await("the closed settlement notice", () -> rows(id).equals(List.of("REFUND_SETTLED:SENT")));
            assertThat(messages()).as(status).isEmpty();
            publish("booking.events", UUID.randomUUID(), "BookingRefunded", id,
                    payload(id).put("refundedPaise", 25000));
            await("the refund mail", () -> rows(id).equals(List.of("REFUNDED:SENT", "REFUND_SETTLED:SENT")));
            settle();
            assertThat(messages()).as(status).hasSize(1);
            assertThat(subject(messages().get(0))).isEqualTo("SeatFlow: your booking has been refunded");
        }
    }

    @Test
    void aCustomerCancelRefundIsAnnouncedWhenItSettles() throws Exception {
        for (String status : List.of("CANCELLATION_PENDING", "CANCELLED")) {
            mailhog("DELETE", "/api/v1/messages");
            UUID id = booking(status, ADDRESS);
            publishRefundSettled(id);
            await("the refund mail", () -> rows(id).equals(List.of("REFUND_SETTLED:SENT")));
            assertThat(messages()).as(status).hasSize(1);
            assertThat(subject(messages().get(0))).isEqualTo("SeatFlow: your refund is complete");
        }
    }

    @Test
    void aRecipientRefusedForGoodIsGivenUpAndTheAddressStaysOutOfTheLog(CapturedOutput output) throws Exception {
        smtp.refuseRecipientsWith = 550;
        UUID id = booking("FAILED_PAYMENT", ADDRESS);
        publish("booking.events", UUID.randomUUID(), "BookingFailed", id, payload(id));
        await("undeliverable", () -> rows(id).equals(List.of("FAILED:UNDELIVERABLE")));
        assertThat(retries(id)).isZero();
        assertThat(smtp.refusals.get()).isEqualTo(1);
        settle();
        assertThat(smtp.refusals.get()).as("not tried again").isEqualTo(1);
        assertThat(output.getAll()).contains("recipient_rejected").doesNotContain(ADDRESS);
    }

    @Test
    void aTemporaryRecipientRefusalIsRetried(CapturedOutput output) throws Exception {
        smtp.refuseRecipientsWith = 450;
        UUID id = booking("FAILED_PAYMENT", ADDRESS);
        publish("booking.events", UUID.randomUUID(), "BookingFailed", id, payload(id));
        await("two failed attempts", () -> retries(id) >= 2);
        assertThat(rows(id)).containsExactly("FAILED:PENDING");
        smtp.refuseRecipientsWith = 0;
        await("the mail", () -> rows(id).equals(List.of("FAILED:SENT")));
        assertThat(messages()).hasSize(1);
        assertThat(output.getAll()).doesNotContain(ADDRESS);
    }

    @Test
    void aBookingWithoutAUsableAddressIsGivenUpAndAlerted(CapturedOutput output) throws Exception {
        UUID id = booking("FAILED_PAYMENT", "alice@example.test\r\nBcc: mallory@evil.test");
        publish("booking.events", UUID.randomUUID(), "BookingFailed", id, payload(id));
        await("undeliverable", () -> rows(id).equals(List.of("FAILED:UNDELIVERABLE")));
        assertThat(messages()).isEmpty();
        assertThat(output.getAll()).contains("undeliverable").doesNotContain("mallory").doesNotContain(ADDRESS);
    }

    // ---- fixtures ----

    private static void publishRefundSettled(UUID bookingId) throws Exception {
        publish("payment.events", UUID.randomUUID(), "RefundSettled", UUID.randomUUID(), payload(bookingId)
                .put("refundId", UUID.randomUUID().toString()).put("paymentId", UUID.randomUUID().toString())
                .put("amountPaise", 25000).put("ledgerTransactionId", UUID.randomUUID().toString()));
    }

    private static String subject(JsonNode mail) {
        return mail.path("Content").path("Headers").path("Subject").get(0).asText();
    }

    private static UUID confirmedBooking() {
        return booking("CONFIRMED", ADDRESS);
    }

    private static UUID booking(String status, String email) {
        UUID id = UUID.randomUUID();
        STATUS.put(id.toString(), status);
        EMAIL.put(id.toString(), email);
        return id;
    }

    private static ObjectNode payload(UUID bookingId) {
        return JSON.createObjectNode().put("bookingId", bookingId.toString());
    }

    private static void publish(String topic, UUID eventId, String type, UUID aggregateId, ObjectNode payload)
            throws Exception {
        ObjectNode event = JSON.createObjectNode().put("eventId", eventId.toString()).put("type", type)
                .put("version", 1).put("producer", "it").put("occurredAt", Instant.now().toString())
                .put("aggregateId", aggregateId.toString()).put("aggregateSeq", 1);
        event.putObject("actor").put("id", "it").put("role", "system");
        event.put("correlationId", "corr-" + eventId).put("causationId", "cause-" + eventId)
                .put("traceId", eventId.toString().replace("-", "")).set("payload", payload);
        try (var producer = new KafkaProducer<>(Map.of("bootstrap.servers", KAFKA.getBootstrapServers()),
                new StringSerializer(), new StringSerializer())) {
            producer.send(new ProducerRecord<>(topic, aggregateId.toString(), event.toString())).get();
        }
    }

    private static Admin admin() {
        return Admin.create(Map.of("bootstrap.servers", KAFKA.getBootstrapServers()));
    }

    private static long committed(String topic) {
        try (Admin admin = admin()) {
            OffsetAndMetadata offset = admin.listConsumerGroupOffsets(BookingEventConsumer.GROUP)
                    .partitionsToOffsetAndMetadata().get().get(new TopicPartition(topic, 0));
            return offset == null ? -1 : offset.offset();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static long endOffset(String topic) {
        try (Admin admin = admin()) {
            TopicPartition partition = new TopicPartition(topic, 0);
            return admin.listOffsets(Map.of(partition, org.apache.kafka.clients.admin.OffsetSpec.latest()))
                    .partitionResult(partition).get().offset();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static List<String> rows(UUID bookingId) {
        return jdbc.queryForList("SELECT kind || ':' || status FROM notification WHERE booking_id = ? ORDER BY kind",
                String.class, bookingId);
    }

    private static int retries(UUID bookingId) {
        return jdbc.queryForList("SELECT retry_count FROM notification WHERE booking_id = ?", Integer.class, bookingId)
                .stream().mapToInt(Integer::intValue).sum();
    }

    private static void await(String what, BooleanSupplier done) throws InterruptedException {
        Instant deadline = Instant.now().plus(Duration.ofSeconds(60));
        while (!done.getAsBoolean()) {
            assertThat(Instant.now()).as("timed out waiting for " + what).isBefore(deadline);
            Thread.sleep(100);
        }
    }

    /** A few worker ticks, so that a second mail would have gone out. */
    private static void settle() throws InterruptedException {
        Thread.sleep(1000);
    }

    private static List<JsonNode> messages() throws Exception {
        List<JsonNode> items = new ArrayList<>();
        JSON.readTree(mailhog("GET", "/api/v2/messages?limit=100")).path("items").forEach(items::add);
        return items;
    }

    private static String mailhog(String method, String path) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(
                        "http://" + MAILHOG.getHost() + ":" + MAILHOG.getMappedPort(8025) + path))
                .timeout(Duration.ofSeconds(20)).method(method, HttpRequest.BodyPublishers.noBody()).build();
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(request, HttpResponse.BodyHandlers.ofString()).body();
        }
    }

    private static HttpServer stubBooking() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/token", exchange -> reply(exchange, 200,
                "{\"access_token\":\"it-service-token\",\"expires_in\":300}"));
        server.createContext("/internal/v1/bookings/", exchange -> {
            AUTHORIZATIONS.add(exchange.getRequestHeaders().getFirst("Authorization"));
            String id = exchange.getRequestURI().getPath().split("/")[4];
            if (CONTEXT_FAILURES.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
                reply(exchange, 503, "{\"code\":\"DB_UNAVAILABLE\"}");
                return;
            }
            String status = STATUS.get(id);
            if (status == null) {
                reply(exchange, 404, "{\"code\":\"BOOKING_NOT_FOUND\"}");
                return;
            }
            ObjectNode context = JSON.createObjectNode().put("bookingId", id).put("status", status)
                    .put("contactName", NAME).put("contactEmail", EMAIL.get(id)).put("showId", "show-1")
                    .put("showStartsAt", "2026-12-20T13:30:00Z").put("venueTz", "Asia/Kolkata")
                    .put("amountPaise", 25000).put("somethingNew", true)
                    .put("showCancelled", CANCELLED_SHOWS.contains(id));
            context.putArray("seats").addObject().put("seatId", "A1").put("tier", "GOLD");
            var tickets = context.putArray("tickets");
            if (status.equals("CONFIRMED")) {
                tickets.addObject().put("ticketId", "6f1c3a2e-8d4b-4c19-9a77-2b5e0f9d1c34").put("seatId", "A1")
                        .put("token", TOKEN);
            }
            reply(exchange, 200, context.toString());
        });
        server.start();
        return server;
    }

    private static void reply(com.sun.net.httpserver.HttpExchange exchange, int status, String body)
            throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private static PostgreSQLContainer postgres() {
        PostgreSQLContainer container = new PostgreSQLContainer("postgres:16.4")
                .withCopyFileToContainer(MountableFile.forHostPath(
                        Path.of("../../deploy/compose/postgres/init/01-roles-and-schemas.sh"), 0755),
                        "/docker-entrypoint-initdb.d/01-roles-and-schemas.sh")
                .withEnv("KEYCLOAK_DB_PASSWORD", PASSWORD);
        for (String service : List.of("SEAT", "BOOKING", "PAYMENT", "CATALOG", "AUDIT", "NOTIFICATION")) {
            container.withEnv(service + "_OWNER_PASSWORD", PASSWORD);
            container.withEnv(service + "_APP_PASSWORD", PASSWORD);
        }
        return container;
    }

    /**
     * A TCP forwarder to MailHog's SMTP port. While down it closes every connection before the greeting; with
     * {@code refuseRecipientsWith} set it answers itself and refuses every recipient with that code, quoting the
     * address as real servers do.
     */
    private static final class Forwarder implements AutoCloseable {

        volatile boolean up = true;
        volatile int refuseRecipientsWith;
        final AtomicInteger refusals = new AtomicInteger();
        private final ServerSocket server;

        Forwarder(String host, int port) throws IOException {
            server = new ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1"));
            Thread.ofVirtual().start(() -> {
                while (!server.isClosed()) {
                    try {
                        Socket client = server.accept();
                        if (!up) {
                            client.close();
                            continue;
                        }
                        int code = refuseRecipientsWith;
                        if (code != 0) {
                            Thread.ofVirtual().start(() -> refuse(client, code));
                            continue;
                        }
                        Socket target = new Socket(host, port);
                        pipe(client, target);
                        pipe(target, client);
                    } catch (IOException e) {
                        // closed, or one connection failed
                    }
                }
            });
        }

        private void refuse(Socket client, int code) {
            try (client) {
                var in = new java.io.BufferedReader(
                        new java.io.InputStreamReader(client.getInputStream(), StandardCharsets.US_ASCII));
                var out = client.getOutputStream();
                say(out, "220 stub ready");
                for (String line = in.readLine(); line != null; line = in.readLine()) {
                    String command = line.toUpperCase(java.util.Locale.ROOT);
                    if (command.startsWith("RCPT")) {
                        refusals.incrementAndGet();
                        say(out, code + " <" + ADDRESS + "> mailbox unavailable");
                    } else if (command.startsWith("QUIT")) {
                        say(out, "221 bye");
                        return;
                    } else {
                        say(out, "250 ok");
                    }
                }
            } catch (IOException e) {
                // the client went away
            }
        }

        private static void say(java.io.OutputStream out, String line) throws IOException {
            out.write((line + "\r\n").getBytes(StandardCharsets.US_ASCII));
            out.flush();
        }

        private static void pipe(Socket from, Socket to) {
            Thread.ofVirtual().start(() -> {
                try (from; to) {
                    from.getInputStream().transferTo(to.getOutputStream());
                } catch (IOException e) {
                    // either side closed
                }
            });
        }

        int port() {
            return server.getLocalPort();
        }

        @Override
        public void close() throws IOException {
            server.close();
        }
    }
}
