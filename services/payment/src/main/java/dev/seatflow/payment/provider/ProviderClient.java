package dev.seatflow.payment.provider;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.seatflow.payment.provider.ProviderAnswer.NotFound;
import dev.seatflow.payment.provider.ProviderAnswer.Uncertain;
import dev.seatflow.payment.provider.ProviderModels.CreateProviderPayment;
import dev.seatflow.payment.provider.ProviderModels.Listed;
import dev.seatflow.payment.provider.ProviderModels.PaymentReport;
import dev.seatflow.payment.provider.ProviderModels.Posting;
import dev.seatflow.payment.provider.ProviderModels.PostingPage;
import dev.seatflow.payment.provider.ProviderModels.ProviderPayment;
import dev.seatflow.payment.provider.ProviderModels.ProviderRefund;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BiFunction;
import java.util.function.Function;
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

    // ---- refunds and voids (RFC 0002 5.3, 5.6, 9.2) ------------------------------------------------------------

    /**
     * {@code POST /v1/payments/{providerPaymentId}/refunds}. The idempotency key is the reference, so a resend after a
     * timeout, or after a crash, repeats the same refund and never makes a second one.
     */
    public RefundAnswer createRefund(String reference, UUID providerPaymentId, long amountMinor,
                                     Map<String, String> metadata) {
        ObjectNode json = JSON.createObjectNode().put("reference", reference).put("amountMinor", amountMinor);
        ObjectNode meta = json.putObject("metadata");
        metadata.forEach(meta::put);
        String payload = json.toString();
        return executeRefund("refund-create", () -> request("/v1/payments/" + providerPaymentId + "/refunds")
                .header("Content-Type", "application/json").header("Idempotency-Key", reference)
                .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8)), false);
    }

    /** {@code GET /v1/refunds/by-reference/{reference}}; a 404 is {@link RefundAnswer.NotFound}, not a failure. */
    public RefundAnswer refundByReference(String reference) {
        return executeRefund("refund-by-reference", () -> request("/v1/refunds/by-reference/" + segment(reference)).GET(),
                true);
    }

    /** {@code POST /v1/refunds/{id}/retry}: reopens a failed or escalated provider refund. Same key on a resend. */
    public RefundAnswer retryRefund(UUID providerRefundId, String idempotencyKey) {
        return executeRefund("refund-retry", () -> request("/v1/refunds/" + providerRefundId + "/retry")
                .header("Idempotency-Key", idempotencyKey).POST(HttpRequest.BodyPublishers.noBody()), false);
    }

    /**
     * {@code POST /v1/payments/{id}/retry-void}: reopens an escalated void as {@code mode} ({@code VOID} or
     * {@code REFUND}). {@code 409 NOT_ESCALATED} (what a repeat after a lost response gets) is
     * {@code Uncertain("409:NOT_ESCALATED")}: the caller queries the payment and applies what it shows.
     */
    public ProviderAnswer retryVoid(UUID providerPaymentId, String mode, String idempotencyKey) {
        String payload = JSON.createObjectNode().put("mode", mode).toString();
        return execute("retry-void", () -> request("/v1/payments/" + providerPaymentId + "/retry-void")
                .header("Content-Type", "application/json").header("Idempotency-Key", idempotencyKey)
                .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8)), false);
    }

    // ---- reads for the admin's view of one booking -------------------------------------------------------------

    public ProviderRead<PaymentReport> inspectPayment(String reference) {
        return read("inspect-payment", "/v1/payments/by-reference/" + segment(reference), true, json -> {
            ProviderPayment p = payment(json);
            return p == null ? null : new PaymentReport(p.paymentId(), p.status(), p.amountMinor(), p.currency(),
                    json.path("amountRefundedMinor").asLong(0), p.ledgerTransactionId(), p.failureCode(),
                    p.attention());
        });
    }

    public ProviderRead<ProviderRefund> inspectRefund(String reference) {
        return read("inspect-refund", "/v1/refunds/by-reference/" + segment(reference), true, ProviderClient::refund);
    }

    /** {@code GET /v1/reports/transactions}; {@code after} is the previous page's {@code next}, else null. */
    public ProviderRead<PostingPage> postings(String after) {
        return read("report-transactions",
                "/v1/reports/transactions?limit=500" + (after == null ? "" : "&after=" + segment(after)), false,
                ProviderClient::page);
    }

    /** The page, or null when any part of it is not one: half a report is not shown. */
    static PostingPage page(JsonNode json) {
        if (!json.path("items").isArray()) {
            return null;
        }
        List<Listed> items = new ArrayList<>();
        try {
            for (JsonNode item : json.get("items")) {
                if (!item.path("type").isTextual() || !item.path("amountMinor").canConvertToLong()
                        || !item.path("ledgerTransactionId").isTextual()) {
                    return null;
                }
                items.add(new Listed(item.path("reference").asText(null), uuid(item.path("paymentId")),
                        new Posting(uuid(item.path("ledgerTransactionId")), item.path("type").asText(),
                                item.path("amountMinor").asLong(), item.path("currency").asText(null),
                                item.path("createdAt").asText(null))));
            }
        } catch (IllegalArgumentException e) {
            return null;
        }
        return new PostingPage(items, json.path("next").isTextual() ? json.path("next").asText() : null);
    }

    private <T> ProviderRead<T> read(String operation, String path, boolean missingOn404,
                                     Function<JsonNode, T> value) {
        return this.<ProviderRead<T>>exchange(operation, () -> request(path).GET(), (status, body) -> {
            if (missingOn404 && status == 404) {
                return new ProviderRead.Missing<>();
            }
            JsonNode json = parse(body);
            if (status / 100 != 2) {
                String code = json != null && json.path("code").isTextual() ? json.path("code").asText() : null;
                return new ProviderRead.Unavailable<>(status + ":" + code, status < 500 && status != 429);
            }
            T found = json == null ? null : value.apply(json);
            return found == null ? new ProviderRead.Unavailable<>(status + ":BAD_BODY", true)
                    : new ProviderRead.Found<>(found);
        }, ProviderRead.Unavailable::new);
    }

    private RefundAnswer executeRefund(String operation, Supplier<HttpRequest.Builder> request, boolean query) {
        return exchange(operation, request, (status, body) -> refundAnswer(status, body, query),
                (code, alert) -> new RefundAnswer.Uncertain(code, alert));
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
        return exchange(operation, request, (status, body) -> answer(status, body, byReference),
                (code, alert) -> new Uncertain(code, alert));
    }

    /**
     * One call to the provider: built, bounded, behind the breaker and bulkhead, and turned into an answer of type
     * {@code T}. Nothing here throws for a provider problem.
     */
    private <T> T exchange(String operation, Supplier<HttpRequest.Builder> request, BiFunction<Integer, String, T> parse,
                           BiFunction<String, Boolean, T> uncertain) {
        HttpRequest built;
        try {
            built = request.get().build();          // a malformed base URL is an answer, not an exception
        } catch (IllegalArgumentException e) {
            return counted(operation, uncertain.apply("BAD_CONFIG", true), e);
        }
        Callable<T> call = () -> {
            HttpResponse<String> response = send(built);
            T answer = parse.apply(response.statusCode(), response.body());
            if (response.statusCode() >= 500) {
                throw new ProviderUnavailableException(answer);   // recorded by the breaker
            }
            return answer;
        };
        Callable<T> guarded = Bulkhead.decorateCallable(bulkhead, CircuitBreaker.decorateCallable(breaker, call));
        T result;
        Exception unexpected = null;
        try {
            result = guarded.call();
        } catch (CallNotPermittedException | BulkheadFullException e) {
            result = uncertain.apply("PROVIDER_UNAVAILABLE", false);
        } catch (ProviderUnavailableException e) {
            result = e.answer();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            result = uncertain.apply("INTERRUPTED", false);
        } catch (HttpConnectTimeoutException e) {
            result = uncertain.apply("CONNECT_TIMEOUT", false);
        } catch (HttpTimeoutException e) {
            result = uncertain.apply("TIMEOUT", false);
        } catch (IOException e) {
            result = uncertain.apply("IO_ERROR", false);
        } catch (Exception e) {
            unexpected = e;
            result = uncertain.apply("CLIENT_ERROR", true);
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

    private <T> T counted(String operation, T result, Exception unexpected) {
        if (result instanceof Uncertainty u) {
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

    /** One HTTP answer of a refund call to one {@link RefundAnswer}; a bad body is {@code BAD_BODY}. */
    static RefundAnswer refundAnswer(int status, String body, boolean query) {
        JsonNode json = parse(body);
        String code = json != null && json.path("code").isTextual() ? json.path("code").asText() : null;
        if (query && status == 404) {
            return new RefundAnswer.NotFound();
        }
        if (status / 100 == 2) {
            ProviderRefund refund = json == null ? null : refund(json);
            return refund == null ? new RefundAnswer.Uncertain(status + ":BAD_BODY", true)
                    : RefundAnswer.ofBody(refund, status);
        }
        return RefundAnswer.ofError(status, code);
    }

    /** The refund object, or null when it is not one (no usable status, amount, reference or ids). */
    static ProviderRefund refund(JsonNode json) {
        if (!json.isObject() || !json.path("status").isTextual() || !json.path("amountMinor").canConvertToLong()
                || !json.path("reference").isTextual()) {
            return null;
        }
        try {
            return new ProviderRefund(uuid(json.path("refundId")), uuid(json.path("paymentId")),
                    json.path("reference").asText(), json.path("status").asText(), json.path("amountMinor").asLong(),
                    json.path("currency").asText(null), uuid(json.path("ledgerTransactionId")),
                    json.path("failureCode").isTextual() ? json.path("failureCode").asText() : null,
                    json.path("attention").asBoolean(false));
        } catch (IllegalArgumentException e) {
            return null;
        }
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
