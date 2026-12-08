package com.ledger.ledgerservice.webhook;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "holds.enabled=false", "ledger.outbox.enabled=false", "ledger.merchant.enabled=true",
        // The tests drive the dispatcher themselves (WebhookScheduleIT covers the timer).
        "ledger.webhook.dispatch.enabled=false"})
@ActiveProfiles("test")
class WebhookDispatcherIT {

    private static final String API_KEY = "sk_test_k1_" + "a1".repeat(32);
    private static final String SECRETS = "whsec_test_only,whsec_test_second";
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
        registry.add("ledger.merchant.secret-keys", () -> API_KEY);
        registry.add("ledger.merchant.webhook-secrets", () -> SECRETS);
        registry.add("ledger.merchant.webhook-url", SINK::url);
    }

    @Autowired WebhookOutbox outbox;
    @Autowired WebhookDispatcher dispatcher;
    @Autowired JdbcTemplate jdbc;
    @Autowired MeterRegistry meters;
    @Autowired PlatformTransactionManager transactionManager;
    @LocalServerPort int port;

    @BeforeEach
    void clean() {
        jdbc.update("DELETE FROM webhook_event");
        SINK.reset();
    }

    private WebhookDispatcher anotherReplica() {
        return new WebhookDispatcher(jdbc, meters, SECRETS, false);
    }

    private static WebhookData data() {
        UUID payment = UUID.randomUUID();
        return new WebhookData(payment, payment, "ref-" + payment, "succeeded", false, 45000, "INR", "CARD",
                UUID.randomUUID(), null, Map.of("bookingId", "b-1"));
    }

    private UUID enqueue() {
        return new TransactionTemplate(transactionManager)
                .execute(tx -> outbox.enqueue("seatflow", "payment.succeeded", data()));
    }

    private Map<String, Object> row(UUID id) {
        return jdbc.queryForMap("""
                SELECT status, attempts, delivered_at, created_at,
                       EXTRACT(EPOCH FROM next_attempt_at - now())::float8 AS due_in
                  FROM webhook_event WHERE id = ?""", id);
    }

    private void makeDue(UUID id) {
        jdbc.update("UPDATE webhook_event SET next_attempt_at = now() WHERE id = ?", id);
    }

    private double deadAlerts() {
        Counter counter = meters.find("seatflow_alert_total").tag("code", "WEBHOOK_DEAD").counter();
        return counter == null ? 0 : counter.count();
    }

    private static void assertSignedNow(WebhookSink.Delivery delivery) {
        long t = Long.parseLong(delivery.signature().substring(2, delivery.signature().indexOf(',')));
        assertThat(t).isBetween(Instant.now().getEpochSecond() - 30, Instant.now().getEpochSecond() + 1);
        assertThat(delivery.signature()).isEqualTo(WebhookSigner.header(
                List.of("whsec_test_only".getBytes(UTF_8), "whsec_test_second".getBytes(UTF_8)),
                t, delivery.body().getBytes(UTF_8)));
    }

    @Test
    void enqueueNeedsTheCallersTransaction() {
        assertThatThrownBy(() -> outbox.enqueue("seatflow", "payment.succeeded", data()))
                .isInstanceOf(IllegalTransactionStateException.class);
    }

    @Test
    void aRollbackLeavesNoRow() {
        new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
            outbox.enqueue("seatflow", "payment.succeeded", data());
            tx.setRollbackOnly();
        });

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM webhook_event", Integer.class)).isZero();
    }

    @Test
    void crashBeforeSend() {
        UUID id = enqueue();

        anotherReplica().dispatchDue();

        assertThat(SINK.received).hasSize(1);
        WebhookSink.Delivery delivery = SINK.received.get(0);
        assertThat(delivery.contentType()).isEqualTo("application/json");
        assertThat(delivery.eventId()).isEqualTo(id.toString());
        assertThat(delivery.body()).isEqualTo(
                jdbc.queryForObject("SELECT body FROM webhook_event WHERE id = ?", String.class, id));
        assertSignedNow(delivery);
        assertThat(row(id)).containsEntry("status", "DELIVERED").doesNotContainEntry("delivered_at", null);
    }

    @Test
    void aClaimThatDiesIsSentAgainOnlyAfterTheLease() {
        UUID id = enqueue();
        assertThat(dispatcher.claim()).hasSize(1);

        assertThat(anotherReplica().dispatchDue()).isZero();
        assertThat((Double) row(id).get("due_in")).isBetween(25.0, 30.0);

        makeDue(id);
        anotherReplica().dispatchDue();
        assertThat(SINK.received).hasSize(1);
        assertThat(row(id)).containsEntry("status", "DELIVERED");
    }

    @Test
    void aFailureBacksOffDoublingToFiveMinutes() {
        UUID id = enqueue();
        SINK.status = 500;
        double[][] expected = {{0, 1}, {1, 2}, {4, 16}, {8, 256}, {9, 300}, {200, 300}};
        for (double[] step : expected) {
            jdbc.update("UPDATE webhook_event SET attempts = ? WHERE id = ?", (int) step[0], id);
            makeDue(id);

            dispatcher.dispatchDue();

            assertThat(row(id)).containsEntry("status", "PENDING").containsEntry("attempts", (int) step[0] + 1);
            // Up to 25% is taken off as jitter, never added: the delay stays under the cap.
            assertThat((Double) row(id).get("due_in")).isBetween(step[1] * 0.75 - 0.9, step[1]);
        }
    }

    @Test
    void aRedirectIsNotADelivery() {
        for (int status : new int[]{302, 307}) {
            UUID id = enqueue();
            SINK.status = status;
            SINK.location = SINK.redirectTargetUrl();

            dispatcher.dispatchDue();

            assertThat(row(id)).as("%d", status).containsEntry("status", "PENDING").containsEntry("attempts", 1);
        }
        assertThat(SINK.redirectsFollowed).isEmpty();
    }

    @Test
    void deadAndRedeliver() throws Exception {
        UUID id = enqueue();
        jdbc.update("UPDATE webhook_event SET created_at = now() - interval '25 hours' WHERE id = ?", id);
        Object createdAt = row(id).get("created_at");
        SINK.status = 500;
        double alerts = deadAlerts();

        dispatcher.dispatchDue();

        assertThat(row(id)).containsEntry("status", "DEAD");
        assertThat(deadAlerts()).isEqualTo(alerts + 1);
        makeDue(id);
        assertThat(dispatcher.dispatchDue()).isZero();

        assertThat(redeliver(id.toString(), "again-1").statusCode()).isEqualTo(202);
        assertThat(row(id)).containsEntry("status", "DEAD");
        assertThat(deadAlerts()).isEqualTo(alerts + 1);

        SINK.status = 200;
        HttpResponse<String> response = redeliver(id.toString(), "again-1");
        assertThat(response.statusCode()).isEqualTo(202);
        assertThat(response.body()).isEmpty();
        assertThat(row(id)).containsEntry("status", "DELIVERED").containsEntry("created_at", createdAt);
        assertThat(SINK.received).hasSize(3).allMatch(d -> d.eventId().equals(id.toString()));
        assertSignedNow(SINK.received.get(2));
    }

    @Test
    void aDeliveredEventCanBeSentAgainAndStaysDelivered() throws Exception {
        UUID id = enqueue();
        dispatcher.dispatchDue();

        SINK.status = 500;
        redeliver(id.toString(), "k");

        assertThat(SINK.received).hasSize(2);
        assertThat(row(id)).containsEntry("status", "DELIVERED");
    }

    @Test
    void redeliverNeedsAKeyAnIdempotencyKeyAndAnEventOfThisMerchant() throws Exception {
        UUID id = enqueue();
        jdbc.update("INSERT INTO merchant (merchant_id, webhook_url) VALUES ('other', ?) ON CONFLICT DO NOTHING",
                SINK.url());
        UUID foreign = UUID.randomUUID();
        jdbc.update("INSERT INTO webhook_event (id, merchant_id, type, body) VALUES (?, 'other', 't', '{}')", foreign);

        for (String key : new String[]{null, "  "}) {
            HttpResponse<String> response = redeliver(id.toString(), key);
            assertThat(response.statusCode()).isEqualTo(400);
            assertThat(response.body()).contains("\"code\":\"IDEMPOTENCY_KEY_REQUIRED\"");
        }
        for (String unknown : List.of(UUID.randomUUID().toString(), "not-a-uuid", foreign.toString())) {
            HttpResponse<String> response = redeliver(unknown, "k");
            assertThat(response.statusCode()).as(unknown).isEqualTo(404);
            assertThat(response.body()).as(unknown).contains("\"code\":\"NOT_FOUND\"");
        }
        HttpResponse<String> anonymous = HttpClient.newHttpClient().send(HttpRequest.newBuilder(redeliverUri(
                        id.toString())).header("Idempotency-Key", "k").POST(HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(anonymous.statusCode()).isEqualTo(401);
        assertThat(SINK.received).isEmpty();
    }

    @Test
    void twoReplicas() throws Exception {
        List<UUID> ids = new ArrayList<>();
        for (int i = 0; i < 200; i++) {
            ids.add(enqueue());
        }
        CyclicBarrier start = new CyclicBarrier(2);
        List<CompletableFuture<Void>> replicas = new ArrayList<>();
        for (WebhookDispatcher replica : List.of(dispatcher, anotherReplica())) {
            replicas.add(CompletableFuture.runAsync(() -> {
                try {
                    start.await();
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
                int claimed;
                do {
                    claimed = replica.dispatchDue();
                    assertThat(claimed).isLessThanOrEqualTo(20);
                } while (claimed > 0);
            }));
        }
        CompletableFuture.allOf(replicas.toArray(CompletableFuture[]::new)).get();

        assertThat(SINK.received).extracting(WebhookSink.Delivery::eventId)
                .containsExactlyInAnyOrderElementsOf(ids.stream().map(UUID::toString).toList());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM webhook_event WHERE status = 'DELIVERED'",
                Integer.class)).isEqualTo(200);
    }

    @Test
    void aSlowReceiverDoesNotHoldABatchPastTheClaim() {
        for (int i = 0; i < 20; i++) {
            enqueue();
        }
        SINK.delayMillis = 15_000;
        Instant start = Instant.now();

        assertThat(dispatcher.dispatchDue()).isEqualTo(20);

        assertThat(Duration.between(start, Instant.now())).isLessThan(Duration.ofSeconds(10));
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM webhook_event WHERE status = 'PENDING' AND attempts = 1", Integer.class))
                .isEqualTo(20);
    }

    private URI redeliverUri(String id) {
        return URI.create("http://127.0.0.1:" + port + "/v1/webhook-events/" + id + "/redeliver");
    }

    private HttpResponse<String> redeliver(String id, String idempotencyKey) throws IOException, InterruptedException {
        HttpRequest.Builder request = HttpRequest.newBuilder(redeliverUri(id))
                .header("Authorization", "Bearer " + API_KEY)
                .POST(HttpRequest.BodyPublishers.noBody());
        if (idempotencyKey != null) {
            request.header("Idempotency-Key", idempotencyKey);
        }
        return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
}
