package dev.seatflow.booking.seat;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.seatflow.platform.security.ServiceTokenProvider;
import dev.seatflow.platform.security.TokenUnavailableException;
import dev.seatflow.platform.web.CorrelationFilter;
import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.bulkhead.BulkheadFullException;
import io.github.resilience4j.bulkhead.BulkheadRegistry;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Booking's view of Seat's internal reservation API (RFC 0002 sections 6.3, 6.6, 7.2; RFC 0001). Every call carries a
 * service token, has a timeout (connect 500 ms, read 3 s, headers and body together) and runs behind the
 * Resilience4j breaker and bulkhead {@code seat}. Nothing is thrown for an answer: each is classified into a result
 * the caller acts on, and an answer that is not in the contract is never guessed at (a bug, or a retry where a
 * retry is safe).
 *
 * <p>It has its own lenient {@link ObjectMapper}: Booking's Spring mapper rejects unknown properties, which is right
 * for its own API and wrong for a neighbour that may add a response field.
 */
@Component
public class SeatClient {

    public static final String INSTANCE = "seat";
    private static final Logger LOG = LoggerFactory.getLogger(SeatClient.class);
    private static final ObjectMapper JSON = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    private static final int MAX_BODY_BYTES = 64 * 1024;
    private static final Set<String> REJECTED = Set.of("SEAT_CONFLICT", "HOLD_INVALID", "SHOW_VERSION_MISMATCH",
            "SHOW_NOT_BOOKABLE", "RESERVATION_EXPIRED");

    /** One classified HTTP answer; {@code code} is the body's {@code code} or null. */
    private record Answer(int status, String code, JsonNode body) {
    }

    private final HttpClient http;
    private final String baseUrl;
    private final Duration overallTimeout;
    private final Duration readTimeout;
    private final ObjectProvider<ServiceTokenProvider> tokens;
    private final CircuitBreaker breaker;
    private final Bulkhead bulkhead;

    public SeatClient(@Value("${seat.base-url:http://seat:8080}") String baseUrl,
            @Value("${seat.connect-timeout:500ms}") Duration connectTimeout,
            @Value("${seat.read-timeout:3s}") Duration readTimeout,
            ObjectProvider<ServiceTokenProvider> tokens, CircuitBreakerRegistry breakers, BulkheadRegistry bulkheads) {
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.readTimeout = readTimeout;
        this.overallTimeout = readTimeout.plus(connectTimeout);
        this.tokens = tokens;
        this.http = HttpClient.newBuilder().connectTimeout(connectTimeout).build();
        this.breaker = breakers.circuitBreaker(INSTANCE);
        this.bulkhead = bulkheads.bulkhead(INSTANCE);
    }

    /** {@code POST /internal/v1/reservations}; the body is exactly the contract's seven fields. */
    public ReserveResult reserve(ReserveCommand c) {
        ObjectNode body = JSON.createObjectNode().put("bookingId", c.bookingId().toString())
                .put("showId", c.showId()).put("holdId", c.holdId()).put("userId", c.userId())
                .put("showVersion", c.showVersion());
        body.putObject("fencing").put("generation", c.generation()).put("counter", c.counter());
        body.put("deadline", DateTimeFormatter.ISO_INSTANT.format(c.deadline()));
        Answer a;
        try {
            a = call("POST", "/internal/v1/reservations", body.toString());
        } catch (Transient t) {
            return new ReserveResult.Retry(t.code);
        }
        return switch (a.status) {
            case 200 -> reserved(c.bookingId(), a);
            case 401 -> new ReserveResult.Retry("UNAUTHORIZED");
            case 408, 425, 429 -> new ReserveResult.Retry("HTTP_" + a.status); // transient by definition, never a permanent B4
            case 404 -> "SHOW_NOT_FOUND".equals(a.code) ? new ReserveResult.Rejected(a.code) : bug(a);
            case 409 -> {
                if ("RESERVE_IN_PROGRESS".equals(a.code)) {
                    yield new ReserveResult.Retry(a.code);
                }
                yield a.code != null && REJECTED.contains(a.code) ? new ReserveResult.Rejected(a.code) : bug(a);
            }
            default -> bug(a);
        };
    }

    /** {@code POST /internal/v1/reservations/{bookingId}/confirm} with the versions of every seat. */
    public ConfirmResult confirm(UUID bookingId, Map<String, Long> ownershipVersions) {
        ObjectNode body = JSON.createObjectNode();
        versions(body, ownershipVersions);
        Answer a;
        try {
            a = call("POST", "/internal/v1/reservations/" + bookingId + "/confirm", body.toString());
        } catch (Transient t) {
            return ConfirmResult.RETRY;
        }
        if (a.status == 200) {
            return ConfirmResult.CONFIRMED;
        }
        if (a.status == 401 || a.status == 408 || a.status == 425 || a.status == 429) {
            return ConfirmResult.RETRY;
        }
        if (a.status == 409 && "RESERVATION_LOST".equals(a.code)) {
            return ConfirmResult.LOST;
        }
        LOG.atError().addKeyValue("bookingId", bookingId).addKeyValue("httpStatus", a.status)
                .addKeyValue("seatCode", a.code).log("seat confirm answered outside the contract");
        return ConfirmResult.BUG;
    }

    /**
     * {@code DELETE /internal/v1/reservations/{bookingId}} with a JSON body (the Java client must send it): a
     * conditional release on booking id and ownership version.
     */
    public ReleaseResult release(UUID bookingId, Map<String, Long> ownershipVersions, String reason) {
        ObjectNode body = JSON.createObjectNode();
        versions(body, ownershipVersions);
        body.put("reason", reason);
        Answer a;
        try {
            a = call("DELETE", "/internal/v1/reservations/" + bookingId, body.toString());
        } catch (Transient t) {
            return ReleaseResult.RETRY;
        }
        if (a.status == 200) {
            return ReleaseResult.RELEASED;
        }
        if (a.status == 409 && "STALE_OWNERSHIP".equals(a.code)) {
            return ReleaseResult.STALE;
        }
        if (a.status == 400 || (a.status == 409 && "SEAT_CONFIRMED".equals(a.code))) {
            LOG.atError().addKeyValue("bookingId", bookingId).addKeyValue("httpStatus", a.status)
                    .addKeyValue("seatCode", a.code).log("seat release refused as a contract bug");
            return ReleaseResult.BUG;
        }
        return ReleaseResult.RETRY;
    }

    private static void versions(ObjectNode body, Map<String, Long> ownershipVersions) {
        ObjectNode node = body.putObject("ownershipVersions");
        new TreeMap<>(ownershipVersions).forEach(node::put);
    }

    private static ReserveResult reserved(UUID bookingId, Answer a) {
        try {
            JsonNode b = a.body;
            if (b == null || !bookingId.toString().equals(b.path("bookingId").asText(null))
                    || !b.path("seats").isArray() || b.path("seats").isEmpty()) {
                return new ReserveResult.Retry("BAD_RESPONSE");
            }
            Map<String, Long> versions = new TreeMap<>();
            for (JsonNode seat : b.path("seats")) {
                if (!seat.path("seatId").isTextual() || !seat.path("ownershipVersion").isIntegralNumber()
                        || !seat.path("ownershipVersion").canConvertToLong()) {
                    return new ReserveResult.Retry("BAD_RESPONSE");
                }
                versions.put(seat.path("seatId").asText(), seat.path("ownershipVersion").asLong());
            }
            return new ReserveResult.Reserved(Map.copyOf(versions), Instant.parse(b.path("reservedUntil").asText("")));
        } catch (RuntimeException e) {
            // a 200 whose body is unusable: Seat may have committed, and a retry by bookingId replays it
            return new ReserveResult.Retry("BAD_RESPONSE");
        }
    }

    private static ReserveResult bug(Answer a) {
        LOG.atError().addKeyValue("httpStatus", a.status).addKeyValue("seatCode", a.code)
                .log("seat reserve answered outside the contract");
        return new ReserveResult.ContractBug(a.code != null ? a.code : "HTTP_" + a.status);
    }

    /** A failure of the exchange itself (I/O, timeout, 5xx, no token, breaker open): the caller retries. */
    private static final class Transient extends Exception {
        private final String code;

        Transient(String code) {
            super(code, null, false, false);
            this.code = code;
        }
    }

    private static final class NoTokenException extends RuntimeException {
        NoTokenException() {
            super("no service credentials configured", null, false, false);
        }
    }

    private Answer call(String method, String path, String body) throws Transient {
        Callable<Answer> exchange = () -> {
            Answer a = send(request(method, path, body));
            if (a.status >= 500) {
                throw new SeatUnavailableException(a.code != null ? a.code : "HTTP_" + a.status);
            }
            return a;
        };
        Answer a;
        try {
            a = Bulkhead.decorateCallable(bulkhead, CircuitBreaker.decorateCallable(breaker, exchange)).call();
        } catch (SeatUnavailableException e) {
            throw new Transient(e.getMessage());
        } catch (TokenUnavailableException | NoTokenException e) {
            throw new Transient("NO_SERVICE_TOKEN");
        } catch (CallNotPermittedException e) {
            throw new Transient("SEAT_CIRCUIT_OPEN");
        } catch (BulkheadFullException e) {
            throw new Transient("SEAT_BULKHEAD_FULL");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Transient("INTERRUPTED");
        } catch (java.net.http.HttpTimeoutException e) {
            throw new Transient("SEAT_TIMEOUT");
        } catch (Exception e) {
            // the message of an I/O error can quote a URL, so only the type is kept
            LOG.atWarn().addKeyValue("exceptionType", e.getClass().getSimpleName()).log("seat call failed");
            throw new Transient("SEAT_IO");
        }
        if (a.status == 401) {
            // the token may still look valid by its expiry (rotated key, revoked client): fetch a fresh one next time
            ServiceTokenProvider provider = tokens.getIfAvailable();
            if (provider != null) {
                provider.invalidate();
            }
        }
        return a;
    }

    private HttpRequest request(String method, String path, String body) {
        ServiceTokenProvider provider = tokens.getIfAvailable();
        if (provider == null) {
            throw new NoTokenException();
        }
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(baseUrl + path)).timeout(readTimeout)
                .header("Authorization", "Bearer " + provider.token()).header("Accept", "application/json")
                .header("Content-Type", "application/json")
                .method(method, HttpRequest.BodyPublishers.ofString(body));
        String correlationId = MDC.get(CorrelationFilter.CORRELATION_ID);
        if (correlationId != null && !correlationId.isBlank()) {
            builder.header(CorrelationFilter.HEADER, correlationId);
        }
        return builder.build();
    }

    /** {@code HttpRequest.timeout} ends at the headers; this bounds the body too. */
    private Answer send(HttpRequest built) throws IOException, InterruptedException {
        CompletableFuture<HttpResponse<byte[]>> future = http.sendAsync(built, info -> new CappedBody(MAX_BODY_BYTES));
        HttpResponse<byte[]> response;
        try {
            response = future.get(overallTimeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            throw new java.net.http.HttpTimeoutException("seat exchange exceeded " + overallTimeout.toMillis() + " ms");
        } catch (ExecutionException e) {
            if (e.getCause() instanceof IOException io) {
                throw io;
            }
            throw new IOException("seat exchange failed: " + e.getCause().getClass().getSimpleName());
        } catch (InterruptedException e) {
            future.cancel(true);
            throw e;
        }
        byte[] raw = response.body();
        String text = raw == null ? null : new String(raw, java.nio.charset.StandardCharsets.UTF_8);
        JsonNode body = null;
        String code = null;
        if (text != null && !text.isBlank()) {
            try {
                body = JSON.readTree(text);
                code = body != null && body.path("code").isTextual() ? body.path("code").asText() : null;
            } catch (IOException e) {
                body = null;
            }
        }
        return new Answer(response.statusCode(), code, body);
    }

    /**
     * Reads at most {@code cap} bytes of a body, then cancels the stream: a larger body arrives as null (unusable), so
     * a misbehaving peer cannot make Booking buffer more than the cap.
     */
    private static final class CappedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final int cap;
        private final CompletableFuture<byte[]> result = new CompletableFuture<>();
        private final java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        private java.util.concurrent.Flow.Subscription subscription;
        private boolean tooLarge;

        CappedBody(int cap) {
            this.cap = cap;
        }

        @Override
        public CompletableFuture<byte[]> getBody() {
            return result;
        }

        @Override
        public void onSubscribe(java.util.concurrent.Flow.Subscription s) {
            subscription = s;
            s.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(List<java.nio.ByteBuffer> buffers) {
            if (tooLarge) {
                return;
            }
            for (java.nio.ByteBuffer buffer : buffers) {
                if (out.size() + buffer.remaining() > cap) {
                    tooLarge = true;
                    subscription.cancel();
                    result.complete(null);
                    return;
                }
                byte[] chunk = new byte[buffer.remaining()];
                buffer.get(chunk);
                out.write(chunk, 0, chunk.length);
            }
        }

        @Override
        public void onError(Throwable t) {
            result.completeExceptionally(t);
        }

        @Override
        public void onComplete() {
            result.complete(tooLarge ? null : out.toByteArray());
        }
    }
}
