package dev.seatflow.booking.payment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.seatflow.booking.policy.PolicySnapshot;
import dev.seatflow.booking.policy.PolicySnapshot.Slab;
import dev.seatflow.booking.policy.PolicySource;
import dev.seatflow.platform.security.ServiceTokenProvider;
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
import java.nio.charset.StandardCharsets;
import java.time.Duration;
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
 * Booking's view of Payment's internal API (RFC 0002 section 6). Every call carries a service token, has a timeout
 * (connect 500 ms, read 3 s, headers and body together) and runs behind the Resilience4j breaker and bulkhead
 * {@code payment}. Anything that is not a well-formed 200 is a {@link PaymentUnavailableException}; the caller decides
 * what that means (for the policy: the cache's fail-safe rule).
 */
@Component
public class PaymentClient implements PolicySource {

    public static final String INSTANCE = "payment";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MAX_BODY_CHARS = 64 * 1024;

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
        return builder.build();
    }

    /** {@code HttpRequest.timeout} ends at the headers; this bounds the body too. */
    private HttpResponse<String> send(HttpRequest built) throws IOException, InterruptedException {
        CompletableFuture<HttpResponse<String>> future = http.sendAsync(built, HttpResponse.BodyHandlers.ofString());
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
