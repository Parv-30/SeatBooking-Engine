package com.ledger.ledgerservice.webhook;

import com.ledger.ledgerservice.merchant.MerchantBootstrap;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static java.nio.charset.StandardCharsets.UTF_8;

/**
 * Delivers {@code webhook_event} rows, at least once, from any number of replicas. A claim pushes
 * {@code next_attempt_at} 30 seconds ahead (the lease) and commits before anything is sent; a
 * replica that dies leaves the row to be claimed again. No transaction is open during a send. Failed
 * rows back off 1 s doubling to 5 min, less up to 25% of jitter, and become {@code DEAD} after 24 hours.
 */
@Component
@ConditionalOnProperty(name = "ledger.merchant.enabled", havingValue = "true")
public class WebhookDispatcher {

    private static final Logger log = LoggerFactory.getLogger(WebhookDispatcher.class);
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(1);
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(5);
    private static final long MAX_BACKOFF_SECONDS = 300;
    private static final double JITTER = 0.25;

    // MATERIALIZED: as a plain IN (...) subquery the planner may run it again and claim past the limit.
    private static final String CLAIM = """
            WITH due AS MATERIALIZED (
                SELECT id FROM webhook_event WHERE status = 'PENDING' AND next_attempt_at <= now()
                 ORDER BY next_attempt_at LIMIT 20 FOR UPDATE SKIP LOCKED)
            UPDATE webhook_event e SET next_attempt_at = now() + interval '30 seconds'
              FROM due, merchant m
             WHERE e.id = due.id AND m.merchant_id = e.merchant_id
            RETURNING e.id, m.webhook_url, e.body, e.attempts
            """;

    private static final RowMapper<Event> EVENT = (rs, row) -> new Event(
            rs.getObject("id", UUID.class), rs.getString("webhook_url"), rs.getString("body"), rs.getInt("attempts"));

    record Event(UUID id, String url, String body, int attempts) {
    }

    private final JdbcTemplate jdbc;
    private final MeterRegistry meters;
    private final List<byte[]> secrets;
    private final boolean scheduleEnabled;
    // HTTP/1.1, and redirects are not followed: only the configured URL can acknowledge.
    private final HttpClient http = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1).connectTimeout(CONNECT_TIMEOUT).build();

    public WebhookDispatcher(JdbcTemplate jdbc, MeterRegistry meters,
                             @Value("${ledger.merchant.webhook-secrets}") String webhookSecrets,
                             @Value("${ledger.webhook.dispatch.enabled:true}") boolean scheduleEnabled) {
        this.jdbc = jdbc;
        this.meters = meters;
        this.secrets = MerchantBootstrap.oneOrTwo(webhookSecrets, "LEDGER_WEBHOOK_SECRETS").stream()
                .map(secret -> secret.getBytes(UTF_8)).toList();
        this.scheduleEnabled = scheduleEnabled;
    }

    /** Scheduled trigger. {@code ledger.webhook.dispatch.enabled=false} turns off only the timer. */
    @Scheduled(fixedDelayString = "${ledger.webhook.dispatch.interval-ms:1000}")
    void tick() {
        if (scheduleEnabled) {
            dispatchDue();
        }
    }

    /**
     * Claims and sends one batch. The rows are sent concurrently, so the batch ends well inside the
     * claim however slow the receiver is.
     *
     * @return the number of rows claimed
     */
    public int dispatchDue() {
        List<Event> events = claim();
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            events.forEach(event -> executor.execute(() -> deliver(event)));
        }
        return events.size();
    }

    List<Event> claim() {
        return jdbc.query(CLAIM, EVENT);
    }

    /**
     * Sends one event of this merchant now, whatever its status. An acknowledgement marks it
     * delivered; a failure changes nothing, so a {@code DEAD} row stays {@code DEAD}.
     *
     * @return false if the merchant has no such event
     */
    public boolean redeliver(String merchantId, UUID id) {
        Optional<Event> event = jdbc.query("""
                SELECT e.id, m.webhook_url, e.body, e.attempts FROM webhook_event e
                  JOIN merchant m ON m.merchant_id = e.merchant_id
                 WHERE e.id = ? AND e.merchant_id = ?
                """, EVENT, id, merchantId).stream().findFirst();
        event.ifPresent(found -> {
            if (send(found)) {
                markDelivered(found);
            }
        });
        return event.isPresent();
    }

    private void deliver(Event event) {
        try {
            if (send(event)) {
                markDelivered(event);
            } else {
                markFailed(event);
            }
        } catch (RuntimeException e) {
            // The row keeps its lease and is claimed again when it runs out.
            log.error("The outcome of webhook {} could not be recorded", event.id(), e);
        }
    }

    /** True only for a 2xx within the time limit. Every attempt is signed with the current time. */
    private boolean send(Event event) {
        CompletableFuture<HttpResponse<Void>> response = null;
        try {
            byte[] body = event.body().getBytes(UTF_8);
            HttpRequest request = HttpRequest.newBuilder(URI.create(event.url()))
                    .header("Content-Type", "application/json")
                    .header("X-Ledger-Signature", WebhookSigner.header(secrets, Instant.now().getEpochSecond(), body))
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                    .build();
            response = http.sendAsync(request, HttpResponse.BodyHandlers.discarding());
            // A limit on the whole exchange: a receiver that trickles its answer is cut off too.
            int status = response.get(CONNECT_TIMEOUT.plus(READ_TIMEOUT).toMillis(), TimeUnit.MILLISECONDS)
                    .statusCode();
            if (status / 100 == 2) {
                return true;
            }
            log.warn("Webhook {} was answered with status {}", event.id(), status);
        } catch (TimeoutException | ExecutionException | IllegalArgumentException e) {
            Throwable cause = e instanceof ExecutionException ? e.getCause() : e;
            log.warn("Webhook {} could not be sent: {}", event.id(), cause.getClass().getSimpleName());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            if (response != null) {
                response.cancel(true);
            }
        }
        return false;
    }

    private void markDelivered(Event event) {
        jdbc.update("UPDATE webhook_event SET status = 'DELIVERED', delivered_at = now() "
                + "WHERE id = ? AND status <> 'DELIVERED'", event.id());
    }

    /**
     * The wait after the given number of failed attempts. Jitter only shortens it, so that rows which
     * failed together do not all return together and the cap still holds.
     *
     * @param random in [0, 1]
     */
    static double retryDelaySeconds(int attempts, double random) {
        long base = Math.min(1L << Math.min(attempts - 1, 20), MAX_BACKOFF_SECONDS);
        return base * (1 - JITTER * random);
    }

    private void markFailed(Event event) {
        int attempts = event.attempts() + 1;
        double delay = retryDelaySeconds(attempts, ThreadLocalRandom.current().nextDouble());
        // Fenced on the claimed attempt count, so a holder that outlived its lease changes nothing.
        List<String> status = jdbc.queryForList("""
                UPDATE webhook_event SET attempts = ?, next_attempt_at = now() + make_interval(secs => ?),
                       status = CASE WHEN now() - created_at > interval '24 hours' THEN 'DEAD' ELSE 'PENDING' END
                 WHERE id = ? AND status = 'PENDING' AND attempts = ?
                RETURNING status
                """, String.class, attempts, delay, event.id(), event.attempts());
        if (status.contains("DEAD")) {
            meters.counter("seatflow_alert_total", "code", "WEBHOOK_DEAD").increment();
            log.error("alert=WEBHOOK_DEAD webhook {} was not delivered in 24 hours ({} attempts); redeliver it "
                    + "once the receiver is fixed", event.id(), attempts);
        }
    }
}
