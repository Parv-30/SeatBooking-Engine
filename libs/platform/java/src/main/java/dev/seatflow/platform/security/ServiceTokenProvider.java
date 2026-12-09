package dev.seatflow.platform.security;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Client-credentials tokens for calls between services: cached until 30 s before expiry, one
 * request at a time, and a still valid cached token survives a token endpoint outage. Neither the
 * secret nor a token is ever logged.
 */
public class ServiceTokenProvider implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(ServiceTokenProvider.class);
    private static final Duration EARLY_REFRESH = Duration.ofSeconds(30);
    private static final Duration WAIT_MARGIN = Duration.ofSeconds(1);
    private static final ObjectMapper JSON = new ObjectMapper();

    private record Cached(String value, Instant refreshAt, Instant expiresAt) {}

    private final URI tokenUrl;
    private final String authorization;
    private final Duration readTimeout;
    private final Clock clock;
    private final HttpClient http;
    private final AtomicReference<CompletableFuture<Cached>> inFlight = new AtomicReference<>();
    private volatile Cached cached;

    public ServiceTokenProvider(URI tokenUrl, String clientId, String clientSecret,
            Duration connectTimeout, Duration readTimeout, Clock clock) {
        if (tokenUrl == null || clientId == null || clientId.isBlank()
                || clientSecret == null || clientSecret.isBlank()) {
            throw new IllegalArgumentException("token url, client id and client secret are required");
        }
        this.tokenUrl = tokenUrl;
        // RFC 6749 2.3.1: both parts are form encoded before the Basic encoding.
        String pair = URLEncoder.encode(clientId, StandardCharsets.UTF_8) + ":"
                + URLEncoder.encode(clientSecret, StandardCharsets.UTF_8);
        this.authorization = "Basic " + Base64.getEncoder().encodeToString(pair.getBytes(StandardCharsets.UTF_8));
        this.readTimeout = readTimeout;
        this.clock = clock;
        this.http = HttpClient.newBuilder().connectTimeout(connectTimeout).build();
    }

    /** @throws TokenUnavailableException when there is no valid token and none can be fetched */
    public String token() {
        Cached current = cached;
        if (current != null && clock.instant().isBefore(current.refreshAt())) {
            return current.value();
        }
        var mine = new CompletableFuture<Cached>();
        CompletableFuture<Cached> running = inFlight.compareAndExchange(null, mine);
        if (running == null) {
            refresh(mine);
            running = mine;
        } else if (stillValid(current)) {
            return current.value(); // someone is refreshing; do not wait for it
        }
        try {
            return running.get(readTimeout.plus(WAIT_MARGIN).toNanos(), TimeUnit.NANOSECONDS).value();
        } catch (ExecutionException e) {
            return fallbackOr(e.getCause());
        } catch (TimeoutException e) {
            return fallbackOr(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return fallbackOr(e);
        }
    }

    /**
     * Forgets the cached token, so the next {@link #token()} asks the endpoint again. For a caller that got a 401 with
     * the token it sent (revoked, rotated key): the cached token may still look valid by its expiry.
     */
    public void invalidate() {
        cached = null;
    }

    private String fallbackOr(Throwable cause) {
        Cached fallback = cached;
        if (stillValid(fallback)) {
            return fallback.value();
        }
        throw new TokenUnavailableException("service token unavailable", cause);
    }

    private boolean stillValid(Cached token) {
        return token != null && clock.instant().isBefore(token.expiresAt());
    }

    private void refresh(CompletableFuture<Cached> result) {
        try {
            // Another caller may have finished a refresh between the check and the claim.
            Cached current = cached;
            if (current == null || !clock.instant().isBefore(current.refreshAt())) {
                current = fetch();
                cached = current;
            }
            result.complete(current);
        } catch (IOException | TimeoutException | RuntimeException e) {
            LOG.atWarn().addKeyValue("exceptionType", e.getClass().getName()).log("service token request failed");
            result.completeExceptionally(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            result.completeExceptionally(e);
        } catch (Error e) {
            result.completeExceptionally(e); // waiting callers must not hang
            throw e;
        } finally {
            inFlight.compareAndSet(result, null);
        }
    }

    private Cached fetch() throws IOException, InterruptedException, TimeoutException {
        Instant requestedAt = clock.instant();
        HttpRequest request = HttpRequest.newBuilder(tokenUrl)
                .timeout(readTimeout)
                .header("Authorization", authorization)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString("grant_type=client_credentials"))
                .build();
        HttpResponse<String> response = send(request);
        if (response.statusCode() != 200) {
            throw new IOException("token endpoint answered " + response.statusCode());
        }
        JsonNode body;
        try {
            body = JSON.readTree(response.body());
        } catch (IOException e) {
            // The parser's message can quote the body, which may hold a token.
            throw new IOException("token endpoint answered with unreadable JSON");
        }
        String token = body.path("access_token").asText("");
        long lifetime = body.path("expires_in").asLong(0);
        if (token.isEmpty() || lifetime <= 0) {
            throw new IOException("token endpoint answered without a token");
        }
        Instant expiresAt = requestedAt.plusSeconds(lifetime);
        return new Cached(token, expiresAt.minus(EARLY_REFRESH), expiresAt);
    }

    /** {@code HttpRequest.timeout} ends at the response headers; this bounds the body too. */
    private HttpResponse<String> send(HttpRequest request)
            throws IOException, InterruptedException, TimeoutException {
        var exchange = http.sendAsync(request, HttpResponse.BodyHandlers.ofString());
        try {
            return exchange.get(readTimeout.toNanos(), TimeUnit.NANOSECONDS);
        } catch (ExecutionException e) {
            throw new IOException("token request failed", e.getCause());
        } finally {
            exchange.cancel(true); // no effect once it completed
        }
    }

    @Override
    public void close() {
        http.shutdownNow();
    }
}
