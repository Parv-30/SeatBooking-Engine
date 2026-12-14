package dev.seatflow.booking.pricing;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.seatflow.booking.http.CappedBody;
import dev.seatflow.platform.admin.ApiException;
import dev.seatflow.platform.security.ServiceTokenProvider;
import dev.seatflow.platform.web.CorrelationFilter;
import dev.seatflow.platform.web.Traces;
import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.opentelemetry.context.Scope;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.ObjectProvider;

/**
 * Catalog's pricing view (RFC 0002 section 4.2), asked for on every new booking: nothing is cached and there is no
 * fallback price. An unknown show is {@code 404 SHOW_NOT_FOUND}; anything else that is not an exactly usable answer
 * (outage, timeout, open breaker, no token, a missing, converted or out-of-range value) is
 * {@code 503 PRICING_UNAVAILABLE}, and nothing has been written yet (F27).
 */
public class CatalogShowPricing implements ShowPricingPort {

    public static final String INSTANCE = "catalog";
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final int MAX_BODY = 1024 * 1024;
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_.:-]{1,64}");
    private static final Logger LOG = LoggerFactory.getLogger(CatalogShowPricing.class);

    private final HttpClient http;
    private final String baseUrl;
    private final Duration readTimeout;
    private final Duration overallTimeout;
    private final ObjectProvider<ServiceTokenProvider> tokens;
    private final CircuitBreaker breaker;
    private final Bulkhead bulkhead;

    public CatalogShowPricing(String baseUrl, Duration connectTimeout, Duration readTimeout,
            ObjectProvider<ServiceTokenProvider> tokens, CircuitBreaker breaker, Bulkhead bulkhead) {
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.readTimeout = readTimeout;
        this.overallTimeout = readTimeout.plus(connectTimeout);
        this.tokens = tokens;
        this.breaker = breaker;
        this.bulkhead = bulkhead;
        this.http = HttpClient.newBuilder().connectTimeout(connectTimeout).build();
    }

    private record Answer(int status, byte[] body) {}

    @Override
    public ShowPricing get(String showId) {
        // the id becomes a path segment: nothing that could name another path
        if (showId == null || !ID.matcher(showId).matches() || showId.equals(".") || showId.equals("..")) {
            throw new ApiException(404, "SHOW_NOT_FOUND");
        }
        Callable<Answer> call = () -> {
            Answer answer = send(showId);
            if (answer.status() >= 500) {
                throw new IOException("catalog 5xx"); // counted by the breaker
            }
            return answer;
        };
        Answer answer;
        try {
            answer = Bulkhead.decorateCallable(bulkhead, CircuitBreaker.decorateCallable(breaker, call)).call();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw unavailable("INTERRUPTED");
        } catch (Exception e) {
            // the type only: the message of an I/O error can quote a URL
            throw unavailable(e.getClass().getSimpleName());
        }
        JsonNode json = tree(answer.body());
        if (answer.status() == 404 && json != null && "SHOW_NOT_FOUND".equals(json.path("code").asText(""))) {
            throw new ApiException(404, "SHOW_NOT_FOUND");
        }
        if (answer.status() == 401) {
            // the token may still look valid by its expiry (rotated key, revoked client)
            ServiceTokenProvider provider = tokens.getIfAvailable();
            if (provider != null) {
                provider.invalidate();
            }
        }
        if (answer.status() != 200) {
            throw unavailable("HTTP_" + answer.status());
        }
        ShowPricing pricing = parse(json);
        if (pricing == null) {
            throw unavailable("BAD_RESPONSE");
        }
        return pricing;
    }

    private Answer send(String showId) throws Exception {
        HttpRequest.Builder request = HttpRequest
                .newBuilder(URI.create(baseUrl + "/internal/v1/shows/" + showId + "/pricing"))
                .timeout(readTimeout)
                .header("Authorization", "Bearer " + tokens.getObject().token())
                .header("Accept", "application/json");
        String correlationId = MDC.get(CorrelationFilter.CORRELATION_ID);
        if (correlationId != null && !correlationId.isBlank()) {
            request.header(CorrelationFilter.HEADER, correlationId);
        }
        String traceparent = Traces.headerWithoutSpan(MDC.get(CorrelationFilter.TRACE_ID));
        if (traceparent != null) {
            request.header("traceparent", traceparent);
        }
        CompletableFuture<HttpResponse<byte[]>> exchange;
        try (Scope ignored = Traces.join(MDC.get(CorrelationFilter.TRACE_ID))) {
            exchange = http.sendAsync(request.build(), info -> new CappedBody(MAX_BODY));
        }
        try {
            // HttpRequest.timeout ends at the headers; this bounds the body too
            HttpResponse<byte[]> response = exchange.get(overallTimeout.toMillis(), TimeUnit.MILLISECONDS);
            return new Answer(response.statusCode(), response.body());
        } finally {
            exchange.cancel(true); // no effect once it completed
        }
    }

    /** Null when the body is missing, too large or not one JSON value. */
    private static JsonNode tree(byte[] body) {
        try {
            return body == null ? null : JSON.readTree(body);
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * Null unless every field is there with exactly the expected JSON type and range. Read from the tree on purpose:
     * data binding would turn {@code 250.5} or {@code "250"} into a price and a missing version into 0.
     */
    private static ShowPricing parse(JsonNode json) {
        if (json == null || !isLong(json.path("showVersion"), 0, Long.MAX_VALUE) || !isText(json.path("status"))
                || !isText(json.path("startsAtUtc")) || !isText(json.path("venueTz"))
                || !"INR".equals(json.path("currency").asText(""))) {
            return null;
        }
        Instant startsAt;
        try {
            startsAt = Instant.parse(json.path("startsAtUtc").asText());
            ZoneId.of(json.path("venueTz").asText());
        } catch (DateTimeException e) {
            return null;
        }
        Map<String, Long> tiers = new HashMap<>();
        for (Map.Entry<String, JsonNode> tier : json.path("tiers").properties()) {
            if (!isLong(tier.getValue(), 1, FixtureShowPricing.MAX_TIER_PAISE)) {
                return null;
            }
            tiers.put(tier.getKey(), tier.getValue().asLong());
        }
        Map<String, String> seats = new HashMap<>();
        for (Map.Entry<String, JsonNode> seat : json.path("seatTiers").properties()) {
            if (!isText(seat.getValue()) || !tiers.containsKey(seat.getValue().asText())) {
                return null;
            }
            seats.put(seat.getKey(), seat.getValue().asText());
        }
        if (tiers.isEmpty() || seats.isEmpty()) {
            return null;
        }
        return new ShowPricing(json.path("showVersion").asLong(), json.path("status").asText(), startsAt,
                json.path("venueTz").asText(), "INR", tiers, seats, json.path("movieTitle").textValue(),
                json.path("venueName").textValue(), json.path("screenName").textValue());
    }

    private static boolean isLong(JsonNode node, long min, long max) {
        return node.isIntegralNumber() && node.canConvertToLong() && node.asLong() >= min && node.asLong() <= max;
    }

    private static boolean isText(JsonNode node) {
        return node.isTextual() && !node.asText().isBlank();
    }

    private static ApiException unavailable(String reason) {
        LOG.atWarn().addKeyValue("reason", reason).log("no price from catalog");
        return new ApiException(503, "PRICING_UNAVAILABLE");
    }
}
