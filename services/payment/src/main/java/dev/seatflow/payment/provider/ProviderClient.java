package dev.seatflow.payment.provider;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.seatflow.payment.provider.ProviderAnswer.NotFound;
import dev.seatflow.payment.provider.ProviderAnswer.Uncertain;
import dev.seatflow.payment.provider.ProviderModels.CreateProviderPayment;
import dev.seatflow.payment.provider.ProviderModels.ProviderPayment;
import dev.seatflow.platform.web.CorrelationFilter;
import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.bulkhead.BulkheadFullException;
import io.github.resilience4j.bulkhead.BulkheadRegistry;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * The Ledger provider's merchant API (RFC 0002 section 9.2) as seen by the payment worker. Every call has a
 * timeout, runs behind the Resilience4j breaker and bulkhead named {@code provider}, and ends as a
 * {@link ProviderAnswer}: nothing here throws for a provider problem, and nothing but the closed list of 9.2 is
 * ever a definitive failure. The API key is sent as a bearer token and is never logged.
 */
@Component
public class ProviderClient {

    public static final String INSTANCE = "provider";
    private static final Logger LOG = LoggerFactory.getLogger(ProviderClient.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final HttpClient http;
    private final String baseUrl;
    private final String authorization;
    private final Duration readTimeout;
    private final Duration overallTimeout;
    private final MeterRegistry meters;
    private final CircuitBreaker breaker;
    private final Bulkhead bulkhead;

    public ProviderClient(@Value("${provider.base-url:}") String baseUrl, @Value("${provider.api-key:}") String apiKey,
                          @Value("${provider.connect-timeout:500ms}") Duration connectTimeout,
                          @Value("${provider.read-timeout:8s}") Duration readTimeout,
                          CircuitBreakerRegistry breakers, BulkheadRegistry bulkheads, MeterRegistry meters) {
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.authorization = "Bearer " + apiKey;
        this.readTimeout = readTimeout;
        this.overallTimeout = readTimeout.plus(connectTimeout);   // headers and body together
        this.meters = meters;
        this.http = HttpClient.newBuilder().connectTimeout(connectTimeout).build();
        this.breaker = breakers.circuitBreaker(INSTANCE);
        this.bulkhead = bulkheads.bulkhead(INSTANCE);
    }

    /** {@code POST /v1/payments}. A resend after a timeout uses the same {@code idempotencyKey}, never a new one. */
    public ProviderAnswer createPayment(String idempotencyKey, CreateProviderPayment body) {
        ObjectNode json = JSON.createObjectNode().put("reference", body.reference())
                .put("amountMinor", body.amountMinor()).put("currency", body.currency());
        json.putObject("method").put("type", "CARD").put("cardToken", body.cardToken());
        json.put("captureBy", body.captureBy().toString());
        ObjectNode metadata = json.putObject("metadata");
        body.metadata().forEach(metadata::put);
        String payload = json.toString();
        return execute("create", () -> request("/v1/payments").header("Content-Type", "application/json")
                .header("Idempotency-Key", idempotencyKey)
                .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8)), false);
    }

    /** {@code GET /v1/payments/by-reference/{reference}}; the only call where a 404 means {@link NotFound}. */
    public ProviderAnswer byReference(String reference) {
        return execute("by-reference", () -> request("/v1/payments/by-reference/" + segment(reference)).GET(), true);
    }

    /** {@code POST .../resolve}: forces a pre-capture payment to failed, or tombstones a reference with none. */
    public ProviderAnswer resolve(String reference) {
        return execute("resolve", () -> request("/v1/payments/by-reference/" + segment(reference) + "/resolve")
                .header("Idempotency-Key", "resolve:" + reference).POST(HttpRequest.BodyPublishers.noBody()), false);
    }

    private HttpRequest.Builder request(String path) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(baseUrl + path)).timeout(readTimeout)
                .header("Authorization", authorization).header("Accept", "application/json");
        String correlationId = MDC.get(CorrelationFilter.CORRELATION_ID);
        if (correlationId != null && !correlationId.isBlank()) {
            builder.header(CorrelationFilter.HEADER, correlationId);
        }
        return builder;
    }

    private static String segment(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private ProviderAnswer execute(String operation, Supplier<HttpRequest.Builder> request, boolean byReference) {
        HttpRequest built;
        try {
            built = request.get().build();          // a malformed base URL is an answer, not an exception
        } catch (IllegalArgumentException e) {
            return counted(operation, new Uncertain("BAD_CONFIG", true), e);
        }
        Callable<ProviderAnswer> call = () -> {
            HttpResponse<String> response = send(built);
            ProviderAnswer answer = answer(response.statusCode(), response.body(), byReference);
            if (response.statusCode() >= 500) {
                throw new ProviderUnavailableException(answer);   // recorded by the breaker
            }
            return answer;
        };
        Callable<ProviderAnswer> guarded = Bulkhead.decorateCallable(bulkhead,
                CircuitBreaker.decorateCallable(breaker, call));
        ProviderAnswer result;
        Exception unexpected = null;
        try {
            result = guarded.call();
        } catch (CallNotPermittedException | BulkheadFullException e) {
            result = new Uncertain("PROVIDER_UNAVAILABLE", false);
        } catch (ProviderUnavailableException e) {
            result = e.answer();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            result = new Uncertain("INTERRUPTED", false);
        } catch (HttpConnectTimeoutException e) {
            result = new Uncertain("CONNECT_TIMEOUT", false);
        } catch (HttpTimeoutException e) {
            result = new Uncertain("TIMEOUT", false);
        } catch (IOException e) {
            result = new Uncertain("IO_ERROR", false);
        } catch (Exception e) {
            unexpected = e;
            result = new Uncertain("CLIENT_ERROR", true);
        }
        return counted(operation, result, unexpected);
    }

    /**
     * One bounded exchange: headers and body together must arrive within the overall timeout, or the exchange is
     * cancelled. The per-request timeout alone stops at the headers, so a stalled body could hold the worker thread.
     */
    private HttpResponse<String> send(HttpRequest built) throws IOException, InterruptedException {
        CompletableFuture<HttpResponse<String>> future = http.sendAsync(built, HttpResponse.BodyHandlers.ofString());
        try {
            return future.get(overallTimeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            throw new HttpTimeoutException("provider exchange exceeded " + overallTimeout.toMillis() + " ms");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof IOException io) {
                throw io;
            }
            throw new IOException("provider exchange failed: " + cause.getClass().getSimpleName());
        } catch (InterruptedException e) {
            future.cancel(true);
            throw e;
        }
    }

    private ProviderAnswer counted(String operation, ProviderAnswer result, Exception unexpected) {
        if (result instanceof Uncertain u) {
            var log = LOG.atWarn().addKeyValue("operation", operation).addKeyValue("code", u.code())
                    .addKeyValue("alert", u.alert());
            if (unexpected != null) {
                log = log.addKeyValue("exception", unexpected.getClass().getName());   // never the message
            }
            log.log("provider answer is uncertain");
            meters.counter("provider_uncertain_total", "operation", operation, "code", metricCode(u.code())).increment();
        }
        return result;
    }

    /** Status codes and closed-list codes stay as they are; anything else would grow the label set. */
    private static String metricCode(String code) {
        return code != null && code.length() <= 48 && code.matches("[A-Za-z0-9_:.-]+") ? code : "OTHER";
    }

    /** One HTTP answer to one {@link ProviderAnswer}; the body is parsed here, so a bad one is {@code BAD_BODY}. */
    static ProviderAnswer answer(int status, String body, boolean byReference) {
        JsonNode json = parse(body);
        String code = json != null && json.path("code").isTextual() ? json.path("code").asText() : null;
        if (byReference && status == 404) {
            return new NotFound();
        }
        if (status / 100 == 2) {
            ProviderPayment payment = json == null ? null : payment(json);
            return payment == null ? new Uncertain("BAD_BODY", true) : ProviderAnswer.classify(status, code, payment);
        }
        return ProviderAnswer.classify(status, code, null);
    }

    /** The payment object, or null when it is not one (no usable status, amount or reference). */
    static ProviderPayment payment(JsonNode json) {
        if (!json.isObject() || !json.path("status").isTextual() || !json.path("amountMinor").canConvertToLong()
                || !json.path("reference").isTextual()) {
            return null;
        }
        try {
            return new ProviderPayment(uuid(json.path("paymentId")), json.path("reference").asText(),
                    json.path("status").asText(), json.path("amountMinor").asLong(),
                    json.path("currency").asText(null), uuid(json.path("ledgerTransactionId")),
                    json.path("failureCode").isTextual() ? json.path("failureCode").asText() : null,
                    json.path("attention").asBoolean(false));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static UUID uuid(JsonNode node) {
        return node.isTextual() ? UUID.fromString(node.asText()) : null;
    }

    private static JsonNode parse(String body) {
        if (body == null || body.isBlank()) {
            return null;
        }
        try {
            return JSON.readTree(body);
        } catch (IOException e) {
            return null;
        }
    }
}
