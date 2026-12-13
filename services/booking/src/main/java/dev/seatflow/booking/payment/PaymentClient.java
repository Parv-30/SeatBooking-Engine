package dev.seatflow.booking.payment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.seatflow.booking.http.CappedBody;
import dev.seatflow.booking.policy.PolicySnapshot;
import dev.seatflow.booking.policy.PolicySnapshot.Slab;
import dev.seatflow.booking.policy.PolicySource;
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
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Booking's view of Payment's internal API (RFC 0002 section 6). Every call carries a service token, has a timeout
 * (connect 500 ms, read 3 s, headers and body together) and runs behind the Resilience4j breaker and bulkhead
 * {@code payment}. For the reads, an answer outside the contract is a {@link PaymentUnavailableException}; the caller
 * decides what that means (for the policy: the cache's fail-safe rule). The create is classified into a
 * {@link CreateAnswer}. The card token goes into the create body only: never into a log line or an exception.
 */
@Component
public class PaymentClient implements PolicySource {

    public static final String INSTANCE = "payment";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MAX_BODY_CHARS = 64 * 1024;
    private static final Logger LOG = LoggerFactory.getLogger(PaymentClient.class);
    /** The closed list of answers that mean "there is no payment and there will be none" (RFC 0002 6.4). */
    private static final Set<String> NO_PAYMENT = Set.of("BOOKING_CLOSED", "PAY_BY_EXPIRED");
    /** A peer's error code is kept (logs, saga_state) only in this shape, so it cannot echo anything of the request. */
    private static final Pattern ERROR_CODE = Pattern.compile("[A-Z][A-Z0-9_]{0,63}");

    /** One classified HTTP answer; {@code code} is the body's {@code code} (shape checked) or null. */
    private record Answer(int status, String code, JsonNode body) {
    }

    private final HttpClient http;
    private final String baseUrl;
    private final Duration overallTimeout;
    private final Duration readTimeout;
    private final ObjectProvider<ServiceTokenProvider> tokens;
    private final CircuitBreaker breaker;
    private final Bulkhead bulkhead;

    public PaymentClient(@Value("${payment.base-url:http://payment:8080}") String baseUrl,
            @Value("${payment.connect-timeout:500ms}") Duration connectTimeout,
            @Value("${payment.read-timeout:3s}") Duration readTimeout,
            ObjectProvider<ServiceTokenProvider> tokens, CircuitBreakerRegistry breakers, BulkheadRegistry bulkheads) {
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.readTimeout = readTimeout;
        this.overallTimeout = readTimeout.plus(connectTimeout);
        this.tokens = tokens;
        this.http = HttpClient.newBuilder().connectTimeout(connectTimeout).build();
        this.breaker = breakers.circuitBreaker(INSTANCE);
        this.bulkhead = bulkheads.bulkhead(INSTANCE);
    }

    /** {@code GET /internal/v1/refund-policies/active}: the full active policy. */
    @Override
    public PolicySnapshot activePolicy() {
        Callable<PolicySnapshot> call = () -> {
            HttpResponse<String> response = send(request("/internal/v1/refund-policies/active"));
            if (response.statusCode() != 200) {
                throw new PaymentUnavailableException("payment answered " + response.statusCode());
            }
            return parsePolicy(response.body());
        };
        try {
            return Bulkhead.decorateCallable(bulkhead, CircuitBreaker.decorateCallable(breaker, call)).call();
        } catch (PaymentUnavailableException e) {
            throw e;
        } catch (CallNotPermittedException | BulkheadFullException e) {
            throw new PaymentUnavailableException("payment calls are shut off (" + e.getClass().getSimpleName() + ")");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new PaymentUnavailableException("interrupted");
        } catch (Exception e) {
            // I/O errors and timeouts; the message of an I/O error can quote a URL, so only the type is kept
            throw new PaymentUnavailableException("payment call failed: " + e.getClass().getSimpleName());
        }
    }

    /**
     * {@code POST /internal/v1/payments} with {@code Idempotency-Key: booking:{bookingId}:charge}, so every retry is
     * the same payment. Never throws for an answer or a failed exchange.
     */
    public CreateAnswer createPayment(PaymentCommand c) {
        ObjectNode body = JSON.createObjectNode().put("bookingId", c.bookingId().toString())
                .put("userId", c.userId()).put("amountPaise", c.amountPaise()).put("currency", c.currency())
                .put("cardToken", c.cardToken()).put("payBy", DateTimeFormatter.ISO_INSTANT.format(c.payBy()));
        Answer a;
        try {
            a = exchange(() -> builder("/internal/v1/payments")
                    .header("Content-Type", "application/json")
                    .header("Idempotency-Key", "booking:" + c.bookingId() + ":charge")
                    .POST(HttpRequest.BodyPublishers.ofString(body.toString())).build());
        } catch (PaymentUnavailableException e) {
            return new CreateAnswer.Retry(e.getMessage());
        }
        if (a.status() == 202) {
            UUID paymentId = c.bookingId().toString().equals(text(a.body(), "bookingId"))
                    ? uuid(text(a.body(), "paymentId")) : null;
            return paymentId == null ? new CreateAnswer.Retry("BAD_RESPONSE") : new CreateAnswer.Accepted(paymentId);
        }
        if (a.status() == 409 && a.code() != null && NO_PAYMENT.contains(a.code())) {
            return new CreateAnswer.NoPayment(a.code());
        }
        return new CreateAnswer.Retry(a.code() != null ? a.code() : "HTTP_" + a.status());
    }

    /**
     * {@code GET /internal/v1/payments/by-booking/{bookingId}}. Empty only for {@code 404 PAYMENT_NOT_FOUND}.
     *
     * @throws PaymentUnavailableException for every other failure: "no answer" is never "no payment"
     */
    public Optional<PaymentState> byBooking(UUID bookingId) {
        Answer a = exchange(() -> builder("/internal/v1/payments/by-booking/" + bookingId).GET().build());
        if (a.status() == 404 && "PAYMENT_NOT_FOUND".equals(a.code())) {
            return Optional.empty();
        }
        if (a.status() != 200) {
            throw new PaymentUnavailableException("payment answered " + a.status());
        }
        return Optional.of(parseState(bookingId, a.body()));
    }

    static PaymentState parseState(UUID bookingId, JsonNode json) {
        UUID paymentId = uuid(text(json, "paymentId"));
        String status = text(json, "status");
        String currency = text(json, "currency");
        if (paymentId == null || status == null || currency == null
                || !bookingId.toString().equals(text(json, "bookingId"))
                || !json.path("amountPaise").isIntegralNumber() || !json.path("refundForced").isBoolean()) {
            throw new PaymentUnavailableException("payment body has the wrong shape");
        }
        PaymentState.Refund refund = null;
        JsonNode r = json.path("refund");
        if (r.isObject()) {
            UUID refundId = uuid(text(r, "refundId"));
            String refundStatus = text(r, "status");
            if (refundId == null || refundStatus == null || !r.path("amountPaise").isIntegralNumber()) {
                throw new PaymentUnavailableException("payment refund has the wrong shape");
            }
            refund = new PaymentState.Refund(refundId, refundStatus, r.path("amountPaise").asLong());
        }
        JsonNode posted = json.path("postedPaise");
        return new PaymentState(paymentId, bookingId, status, json.path("amountPaise").asLong(), currency,
                uuid(text(json, "ledgerTransactionId")), text(json, "failureCode"), text(json, "escalationReason"),
                posted.isIntegralNumber() ? posted.asLong() : null, text(json, "postedCurrency"),
                json.path("refundForced").asBoolean(), refund);
    }

    private static String text(JsonNode node, String field) {
        return node != null && node.path(field).isTextual() ? node.path(field).asText() : null;
    }

    private static UUID uuid(String value) {
        try {
            return value == null ? null : UUID.fromString(value);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** A request with the service token and the correlation and trace headers. */
    private HttpRequest.Builder builder(String path) {
        ServiceTokenProvider provider = tokens.getIfAvailable();
        if (provider == null) {
            throw new PaymentUnavailableException("NO_SERVICE_TOKEN");
        }
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(baseUrl + path)).timeout(readTimeout)
                .header("Authorization", "Bearer " + provider.token()).header("Accept", "application/json");
        String correlationId = MDC.get(CorrelationFilter.CORRELATION_ID);
        if (correlationId != null && !correlationId.isBlank()) {
            builder.header(CorrelationFilter.HEADER, correlationId);
        }
        String traceparent = Traces.headerWithoutSpan(MDC.get(CorrelationFilter.TRACE_ID));
        if (traceparent != null) {
            builder.header("traceparent", traceparent);
        }
        return builder;
    }

    /**
     * One call behind the bulkhead and breaker. A 5xx or a failed exchange counts against the breaker and is a
     * {@link PaymentUnavailableException} whose message is a code; any other status is returned.
     */
    private Answer exchange(Supplier<HttpRequest> request) {
        Callable<Answer> call = () -> {
            HttpResponse<byte[]> response = await(dispatch(request.get(), info -> new CappedBody(MAX_BODY_CHARS)));
            JsonNode body = null;
            if (response.body() != null && response.body().length > 0) {
                try {
                    body = JSON.readTree(response.body());
                } catch (IOException e) {
                    body = null;
                }
            }
            String code = text(body, "code");
            code = code != null && ERROR_CODE.matcher(code).matches() ? code : null;
            if (response.statusCode() >= 500) {
                throw new PaymentUnavailableException(code != null ? code : "HTTP_" + response.statusCode());
            }
            return new Answer(response.statusCode(), code, body);
        };
        Answer a;
        try {
            a = Bulkhead.decorateCallable(bulkhead, CircuitBreaker.decorateCallable(breaker, call)).call();
        } catch (PaymentUnavailableException e) {
            throw e;
        } catch (TokenUnavailableException e) {
            throw new PaymentUnavailableException("NO_SERVICE_TOKEN");
        } catch (CallNotPermittedException e) {
            throw new PaymentUnavailableException("PAYMENT_CIRCUIT_OPEN");
        } catch (BulkheadFullException e) {
            throw new PaymentUnavailableException("PAYMENT_BULKHEAD_FULL");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new PaymentUnavailableException("INTERRUPTED");
        } catch (java.net.http.HttpTimeoutException e) {
            throw new PaymentUnavailableException("PAYMENT_TIMEOUT");
        } catch (Exception e) {
            // the message of an I/O error can quote a URL, so only the type is kept
            LOG.atWarn().addKeyValue("exceptionType", e.getClass().getSimpleName()).log("payment call failed");
            throw new PaymentUnavailableException("PAYMENT_IO");
        }
        if (a.status() == 401) {
            // the token may still look valid by its expiry (rotated key, revoked client): fetch a fresh one next time
            ServiceTokenProvider provider = tokens.getIfAvailable();
            if (provider != null) {
                provider.invalidate();
            }
        }
        return a;
    }

    private HttpRequest request(String path) {
        ServiceTokenProvider provider = tokens.getIfAvailable();
        if (provider == null) {
            throw new PaymentUnavailableException("no service credentials configured");
        }
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(baseUrl + path)).timeout(readTimeout)
                .header("Authorization", "Bearer " + provider.token()).header("Accept", "application/json").GET();
        String correlationId = MDC.get(CorrelationFilter.CORRELATION_ID);
        if (correlationId != null && !correlationId.isBlank()) {
            builder.header(CorrelationFilter.HEADER, correlationId);
        }
        String traceparent = Traces.headerWithoutSpan(MDC.get(CorrelationFilter.TRACE_ID));
        if (traceparent != null) {
            builder.header("traceparent", traceparent);
        }
        return builder.build();
    }

    /** {@code HttpRequest.timeout} ends at the headers; this bounds the body too. */
    private HttpResponse<String> send(HttpRequest built) throws IOException, InterruptedException {
        return await(dispatch(built, HttpResponse.BodyHandlers.ofString()));
    }

    /** Every exchange starts here, so that the agent continues the trace id this work belongs to. */
    private <T> CompletableFuture<HttpResponse<T>> dispatch(HttpRequest built, HttpResponse.BodyHandler<T> body) {
        try (Scope ignored = Traces.join(MDC.get(CorrelationFilter.TRACE_ID))) {
            return http.sendAsync(built, body);
        }
    }

    private <T> HttpResponse<T> await(CompletableFuture<HttpResponse<T>> future)
            throws IOException, InterruptedException {
        try {
            return future.get(overallTimeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            throw new java.net.http.HttpTimeoutException("payment exchange exceeded " + overallTimeout.toMillis() + " ms");
        } catch (ExecutionException e) {
            if (e.getCause() instanceof IOException io) {
                throw io;
            }
            throw new IOException("payment exchange failed: " + e.getCause().getClass().getSimpleName());
        } catch (InterruptedException e) {
            future.cancel(true);
            throw e;
        }
    }

    static PolicySnapshot parsePolicy(String body) {
        try {
            if (body == null || body.length() > MAX_BODY_CHARS) {
                throw new PaymentUnavailableException("policy body missing or too large");
            }
            JsonNode json = JSON.readTree(body);
            if (json == null || !json.isObject() || !json.path("policyId").isTextual()
                    || !json.path("version").isIntegralNumber() || !json.path("version").canConvertToInt()
                    || !json.path("slabs").isArray()) {
                throw new PaymentUnavailableException("policy body has the wrong shape");
            }
            List<Slab> slabs = new ArrayList<>();
            for (JsonNode item : json.path("slabs")) {
                if (!item.path("minSeconds").isIntegralNumber() || !item.path("minSeconds").canConvertToLong()
                        || !item.path("inclusive").isBoolean() || !item.path("percent").isIntegralNumber()
                        || !item.path("percent").canConvertToInt()) {
                    throw new PaymentUnavailableException("policy slab has the wrong shape");
                }
                slabs.add(new Slab(item.path("minSeconds").asLong(), item.path("inclusive").asBoolean(),
                        item.path("percent").asInt()));
            }
            return new PolicySnapshot(UUID.fromString(json.path("policyId").asText()), json.path("version").asInt(), slabs);
        } catch (IOException | IllegalArgumentException e) {
            throw new PaymentUnavailableException("policy body is not usable: " + e.getClass().getSimpleName());
        }
    }
}
