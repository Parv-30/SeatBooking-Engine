package com.ledger.ledgerservice.provider;

import com.ledger.ledgerservice.testsupport.StubCardGateway;
import com.ledger.ledgerservice.testsupport.StubCardGateway.Scenario;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.containers.PostgreSQLContainer;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/** The provider API on a real Postgres. One container and one context for all provider ITs. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "holds.enabled=false", "ledger.outbox.enabled=false", "ledger.merchant.enabled=true",
        "ledger.webhook.dispatch.enabled=false"})
@ActiveProfiles("test")
abstract class ProviderITBase {

    static final String API_KEY = "sk_test_k1_" + "a1".repeat(32);
    static final String REFERENCE = "b0000000-0000-4000-8000-000000000001";
    static final String TOKEN = "tok_0123456789abcdef";
    static final String CLEARING = "external-clearing-INR";
    static final String REVENUE = "merchant-seatflow-revenue-INR";

    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16.4")
            .withDatabaseName("ledger_db")
            .withUsername("ledger")
            .withPassword("ledger");

    static final StubCardGateway GATEWAY = new StubCardGateway();

    static {
        POSTGRES.start();
    }

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("ledger.merchant.secret-keys", () -> API_KEY);
        registry.add("ledger.merchant.webhook-secrets", () -> "whsec_test_only");
        registry.add("ledger.merchant.webhook-url", () -> "http://127.0.0.1:1/webhooks");
        registry.add("ledger.gateway.url", GATEWAY::url);
        registry.add("ledger.gateway.service-key", () -> StubCardGateway.SERVICE_KEY);
        // Shorter than the stub's stall, so a timeout scenario is one.
        registry.add("ledger.gateway.read-timeout-ms", () -> "1500");
    }

    private static final HttpClient HTTP = HttpClient.newHttpClient();

    @Autowired JdbcTemplate jdbc;
    @Autowired MeterRegistry meters;
    @Autowired PaymentService payments;
    @Autowired PaymentPostingService posting;
    @Autowired PaymentStore store;
    @Autowired CardPaymentDriver driver;
    @Autowired ProviderRecoverySweep sweep;
    @Autowired VoidDriver voids;
    /** Throws where a test wants the process to stop. Reset after every test. */
    @MockitoBean CrashHooks crashHooks;
    @LocalServerPort int port;

    @BeforeEach
    void emptyTheProviderTables() {
        jdbc.update("DELETE FROM webhook_event");
        jdbc.update("DELETE FROM provider_refund");
        jdbc.update("DELETE FROM provider_payment");
        jdbc.update("DELETE FROM reference_tombstone");
        jdbc.update("UPDATE accounts SET status = 'ACTIVE' WHERE account_ref IN (?, ?)", CLEARING, REVENUE);
        GATEWAY.reset();
        // Unless a test says otherwise the card step gets no answer: a new payment stays processing.
        GATEWAY.scenario("authorize", Scenario.ERROR_500_NOT_APPLIED);
    }

    static CreatePaymentRequest request(String reference, long amountMinor) {
        return new CreatePaymentRequest(reference, amountMinor, "INR", new CreatePaymentRequest.Method("CARD", TOKEN),
                Instant.now().plus(1, ChronoUnit.HOURS), Map.of("bookingId", reference));
    }

    static String createBody(String reference, String amount, String token, String captureBy) {
        return """
                {"reference":"%s","amountMinor":%s,"currency":"INR","method":{"type":"CARD","cardToken":"%s"},
                 "captureBy":"%s","metadata":{"bookingId":"%s"}}"""
                .formatted(reference, amount, token, captureBy, reference);
    }

    static String createBody(String reference, long amountMinor) {
        return createBody(reference, Long.toString(amountMinor), TOKEN,
                Instant.now().plus(1, ChronoUnit.HOURS).toString());
    }

    /** A new payment, moved to CAPTURED as the card step would. */
    UUID capturedPayment(String reference) {
        UUID id = payments.insertOrReplay("seatflow", "key-" + reference, request(reference, 45000))
                .payment().paymentId();
        setStatus(id, "CAPTURED");
        return id;
    }

    void setStatus(UUID id, String status) {
        jdbc.update("UPDATE provider_payment SET status = ? WHERE payment_id = ?", status, id);
    }

    String status(UUID id) {
        return jdbc.queryForObject("SELECT status FROM provider_payment WHERE payment_id = ?", String.class, id);
    }

    /** Ends every claim and back-off, as time would. */
    void makeAllDue() {
        jdbc.update("UPDATE provider_payment SET next_attempt_at = now() - interval '1 second'");
        jdbc.update("UPDATE provider_refund SET next_attempt_at = now() - interval '1 second'");
    }

    /** The card step works from now on. */
    static void gatewayWorks() {
        GATEWAY.scenario("authorize", Scenario.SUCCESS);
        GATEWAY.scenario("capture", Scenario.SUCCESS);
    }

    String column(UUID id, String column) {
        return jdbc.queryForObject("SELECT " + column + "::text FROM provider_payment WHERE payment_id = ?",
                String.class, id);
    }

    /** A new payment that nothing has driven yet. */
    UUID newPayment(String reference) {
        return payments.insertOrReplay("seatflow", "key-" + reference, request(reference, 45000))
                .payment().paymentId();
    }

    int count(String sql, Object... args) {
        return jdbc.queryForObject(sql, Integer.class, args);
    }

    int postingsUnder(UUID paymentId) {
        return count("SELECT COUNT(*) FROM transactions WHERE idempotency_key = ?", "pay:" + paymentId);
    }

    int webhooksFor(UUID paymentId) {
        return count("SELECT COUNT(*) FROM webhook_event WHERE body LIKE ?",
                "%\"objectId\":\"" + paymentId + "\"%");
    }

    double alerts(String code) {
        Counter counter = meters.find("seatflow_alert_total").tag("code", code).counter();
        return counter == null ? 0 : counter.count();
    }

    HttpResponse<String> send(String method, String path, Map<String, String> headers, String body) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .method(method, body == null
                        ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        headers.forEach(request::header);
        try {
            return HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static Map<String, String> merchantHeaders(String idempotencyKey) {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Authorization", "Bearer " + API_KEY);
        if (idempotencyKey != null) {
            headers.put("Idempotency-Key", idempotencyKey);
        }
        return headers;
    }

    HttpResponse<String> create(String idempotencyKey, String body) {
        return send("POST", "/v1/payments", merchantHeaders(idempotencyKey), body);
    }

    HttpResponse<String> get(String path) {
        return send("GET", path, merchantHeaders(null), null);
    }

    HttpResponse<String> resolve(String reference, String idempotencyKey) {
        return send("POST", "/v1/payments/by-reference/" + reference + "/resolve",
                merchantHeaders(idempotencyKey), null);
    }

    HttpResponse<String> retryVoid(Object paymentId, String idempotencyKey, String body) {
        return send("POST", "/v1/payments/" + paymentId + "/retry-void", merchantHeaders(idempotencyKey), body);
    }

    /** A captured payment that the ledger cannot take, so the money has to go back. */
    UUID voidPending(String reference) {
        gatewayWorks();
        jdbc.update("UPDATE accounts SET status = 'FROZEN' WHERE account_ref = ?", REVENUE);
        UUID id = newPayment(reference);
        driver.advance(id);
        driver.advance(id);
        driver.advance(id);
        assertThat(status(id)).isEqualTo("VOID_PENDING");
        return id;
    }

    /** One pass of the sweep, with every claim and back-off over. */
    void sweepAgain() {
        makeAllDue();
        sweep.sweepDue();
    }

    /** The gateway requests that name this key or end with it. */
    static List<String> sent(String key) {
        return GATEWAY.requests().stream().filter(r -> r.endsWith(" " + key)).toList();
    }

    int webhooksOfType(UUID paymentId, String type) {
        return count("SELECT COUNT(*) FROM webhook_event WHERE type = ? AND body LIKE ?", type,
                "%\"objectId\":\"" + paymentId + "\"%");
    }

    /** A payment taken all the way: authorized, captured and posted. */
    UUID succeededPayment(String reference) {
        gatewayWorks();
        UUID id = newPayment(reference);
        while (driver.advance(id)) {
            // authorize, capture, post
        }
        assertThat(status(id)).isEqualTo("SUCCEEDED");
        return id;
    }

    static String refundBody(String reference, long amountMinor) {
        return """
                {"reference":"%s","amountMinor":%d,"metadata":{"bookingId":"b1","correlationId":"c1"}}"""
                .formatted(reference, amountMinor);
    }

    HttpResponse<String> refund(Object paymentId, String idempotencyKey, String body) {
        return send("POST", "/v1/payments/" + paymentId + "/refunds", merchantHeaders(idempotencyKey), body);
    }

    HttpResponse<String> retryRefund(Object refundId, String idempotencyKey) {
        return send("POST", "/v1/refunds/" + refundId + "/retry", merchantHeaders(idempotencyKey), null);
    }

    /** A refund accepted with 201; the reference is also the key, as SeatFlow sends it. */
    UUID newRefund(UUID paymentId, String reference, long amountMinor) {
        HttpResponse<String> created = refund(paymentId, reference, refundBody(reference, amountMinor));
        assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
        return UUID.fromString(field(created, "refundId"));
    }

    String refundColumn(UUID refundId, String column) {
        return jdbc.queryForObject("SELECT " + column + "::text FROM provider_refund WHERE refund_id = ?",
                String.class, refundId);
    }

    /** {@code reserved/refunded} of the payment: what counts against its cap. */
    String cap(UUID paymentId) {
        return jdbc.queryForObject("SELECT refund_reserved_minor || '/' || refunded_minor FROM provider_payment "
                + "WHERE payment_id = ?", String.class, paymentId);
    }

    /** What the ledger itself has counted against the payment's charge. */
    long chargeRefundedMinor(UUID paymentId) {
        return jdbc.queryForObject("SELECT refunded_minor FROM transactions WHERE idempotency_key = ?", Long.class,
                "pay:" + paymentId);
    }

    int refundPostings(UUID paymentId) {
        return count("SELECT COUNT(*) FROM transactions r JOIN transactions c ON c.id = r.refund_of_transaction_id "
                + "WHERE c.idempotency_key = ?", "pay:" + paymentId);
    }

    static String field(HttpResponse<String> response, String name) {
        Matcher matcher = Pattern.compile("\"" + name + "\":\"([^\"]*)\"").matcher(response.body());
        assertThat(matcher.find()).as("%s in %s", name, response.body()).isTrue();
        return matcher.group(1);
    }

    /** Runs the tasks at the same moment; an exception is returned in the task's place. */
    static List<Object> race(List<Callable<?>> tasks) {
        CyclicBarrier start = new CyclicBarrier(tasks.size());
        try (ExecutorService executor = Executors.newFixedThreadPool(tasks.size())) {
            List<CompletableFuture<Object>> running = new ArrayList<>();
            for (Callable<?> task : tasks) {
                running.add(CompletableFuture.supplyAsync(() -> {
                    try {
                        start.await();
                        return task.call();
                    } catch (Exception e) {
                        return e;
                    }
                }, executor));
            }
            return running.stream().map(CompletableFuture::join).toList();
        }
    }
}
