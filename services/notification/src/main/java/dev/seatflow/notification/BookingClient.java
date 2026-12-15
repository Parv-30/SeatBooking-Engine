package dev.seatflow.notification;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.seatflow.platform.security.ServiceTokenProvider;
import dev.seatflow.platform.security.TokenUnavailableException;
import dev.seatflow.platform.web.CorrelationFilter;
import dev.seatflow.platform.web.Traces;
import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.bulkhead.BulkheadFullException;
import io.github.resilience4j.bulkhead.BulkheadRegistry;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.opentelemetry.context.Scope;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.MDC;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Booking's {@code GET /internal/v1/bookings/{id}/notification-context}, with this service's own token, a timeout on
 * the whole exchange and the Resilience4j breaker and bulkhead {@code booking}. The body holds PII and ticket tokens,
 * so no failure quotes it. Unknown fields are ignored.
 */
@Component
public class BookingClient {

    static final String INSTANCE = "booking";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MAX_BODY_BYTES = 64 * 1024;

    private record Answer(int status, byte[] body) {
    }

    private final HttpClient http;
    private final String baseUrl;
    private final Duration readTimeout;
    private final Duration overallTimeout;
    private final ObjectProvider<ServiceTokenProvider> tokens;
    private final CircuitBreaker breaker;
    private final Bulkhead bulkhead;

    public BookingClient(@Value("${booking.base-url:http://booking:8080}") String baseUrl,
            @Value("${booking.connect-timeout:500ms}") Duration connectTimeout,
            @Value("${booking.read-timeout:3s}") Duration readTimeout,
            ObjectProvider<ServiceTokenProvider> tokens, CircuitBreakerRegistry breakers, BulkheadRegistry bulkheads) {
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.readTimeout = readTimeout;
        this.overallTimeout = readTimeout.plus(connectTimeout);
        this.tokens = tokens;
        this.http = HttpClient.newBuilder().connectTimeout(connectTimeout).build();
        this.breaker = breakers.circuitBreaker(INSTANCE);
        this.bulkhead = bulkheads.bulkhead(INSTANCE);
    }

    /** @throws BookingUnavailableException for anything but a usable 200 about this booking */
    public BookingContext context(UUID bookingId) {
        Callable<Answer> call = () -> {
            Answer a = send(bookingId);
            if (a.status() >= 500) {
                throw new BookingUnavailableException("HTTP_" + a.status());
            }
            return a;
        };
        Answer answer;
        try {
            answer = Bulkhead.decorateCallable(bulkhead, CircuitBreaker.decorateCallable(breaker, call)).call();
        } catch (BookingUnavailableException e) {
            throw e;
        } catch (TokenUnavailableException e) {
            throw new BookingUnavailableException("NO_SERVICE_TOKEN");
        } catch (CallNotPermittedException e) {
            throw new BookingUnavailableException("BOOKING_CIRCUIT_OPEN");
        } catch (BulkheadFullException e) {
            throw new BookingUnavailableException("BOOKING_BULKHEAD_FULL");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BookingUnavailableException("INTERRUPTED");
        } catch (Exception e) {
            throw new BookingUnavailableException("BOOKING_IO");
        }
        if (answer.status() == 401) {
            ServiceTokenProvider provider = tokens.getIfAvailable();
            if (provider != null) {
                provider.invalidate();
            }
        }
        if (answer.status() != 200) {
            throw new BookingUnavailableException("HTTP_" + answer.status());
        }
        return parse(bookingId, answer.body());
    }

    private Answer send(UUID bookingId) throws IOException, InterruptedException {
        ServiceTokenProvider provider = tokens.getIfAvailable();
        if (provider == null) {
            throw new BookingUnavailableException("NO_SERVICE_TOKEN");
        }
        HttpRequest.Builder request = HttpRequest
                .newBuilder(URI.create(baseUrl + "/internal/v1/bookings/" + bookingId + "/notification-context"))
                .timeout(readTimeout).header("Authorization", "Bearer " + provider.token())
                .header("Accept", "application/json").GET();
        String correlationId = MDC.get(CorrelationFilter.CORRELATION_ID);
        if (correlationId != null && !correlationId.isBlank()) {
            request.header(CorrelationFilter.HEADER, correlationId);
        }
        String traceparent = Traces.headerWithoutSpan(MDC.get(CorrelationFilter.TRACE_ID));
        if (traceparent != null) {
            request.header("traceparent", traceparent);
        }
        HttpRequest built = request.build();
        CompletableFuture<HttpResponse<InputStream>> headers;
        try (Scope ignored = Traces.join(MDC.get(CorrelationFilter.TRACE_ID))) {
            headers = http.sendAsync(built, HttpResponse.BodyHandlers.ofInputStream());
        }
        // HttpRequest.timeout ends at the headers; the second stage bounds the body too, in time and size
        CompletableFuture<Answer> whole = headers.thenApplyAsync(response -> {
            try (InputStream body = response.body()) {
                return new Answer(response.statusCode(), body.readNBytes(MAX_BODY_BYTES + 1));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
        try {
            return whole.get(overallTimeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            headers.thenAccept(response -> close(response.body())); // unblocks the reader of a stalled body
            headers.cancel(true);
            throw new HttpTimeoutException("booking exchange timed out");
        } catch (ExecutionException e) {
            throw new IOException("booking exchange failed");
        }
    }

    private static void close(InputStream body) {
        try {
            body.close();
        } catch (IOException ignored) {
            // the exchange is being abandoned
        }
    }

    static BookingContext parse(UUID bookingId, byte[] body) {
        if (body.length > MAX_BODY_BYTES) {
            throw new BookingUnavailableException("BAD_RESPONSE");
        }
        try {
            JsonNode json = JSON.readTree(body);
            if (json == null || !bookingId.toString().equals(text(json, "bookingId")) || text(json, "status") == null
                    || !json.path("amountPaise").isIntegralNumber() || !json.path("seats").isArray()
                    || !json.path("tickets").isArray()) {
                throw new BookingUnavailableException("BAD_RESPONSE");
            }
            List<BookingContext.Seat> seats = new ArrayList<>();
            for (JsonNode seat : json.path("seats")) {
                seats.add(new BookingContext.Seat(required(seat, "seatId"), required(seat, "tier")));
            }
            List<BookingContext.Ticket> tickets = new ArrayList<>();
            for (JsonNode ticket : json.path("tickets")) {
                tickets.add(new BookingContext.Ticket(UUID.fromString(required(ticket, "ticketId")),
                        required(ticket, "seatId"), required(ticket, "token")));
            }
            return new BookingContext(bookingId, text(json, "status"), text(json, "contactName"),
                    text(json, "contactEmail"), required(json, "showId"),
                    Instant.parse(required(json, "showStartsAt")), text(json, "venueTz"), text(json, "movieTitle"),
                    text(json, "venueName"), text(json, "screenName"), List.copyOf(seats),
                    json.path("amountPaise").asLong(), number(json, "refundPaise"), number(json, "feePaise"),
                    json.path("showCancelled").asBoolean(false), List.copyOf(tickets));
        } catch (IOException | IllegalArgumentException | DateTimeParseException e) {
            // a parser message can quote the body
            throw new BookingUnavailableException("BAD_RESPONSE");
        }
    }

    private static String required(JsonNode node, String field) {
        String value = text(node, field);
        if (value == null) {
            throw new BookingUnavailableException("BAD_RESPONSE");
        }
        return value;
    }

    private static String text(JsonNode node, String field) {
        return node.path(field).isTextual() ? node.path(field).asText() : null;
    }

    private static Long number(JsonNode node, String field) {
        return node.path(field).isIntegralNumber() ? node.path(field).asLong() : null;
    }
}
