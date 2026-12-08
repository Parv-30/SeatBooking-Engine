package com.ledger.ledgerservice.gateway;

import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

/**
 * The internal card API of the gateway (RFC 0002 section 9.6). It never retries: the caller sends
 * the same key again or resolves it. An answer is {@code Ok} or {@code Refused} only if it is one
 * the contract lists; everything else is {@code Unknown}, and an answer that says this caller is
 * wrong also raises an alert. No call may be made inside a database transaction.
 */
@Component
@ConditionalOnProperty(name = "ledger.merchant.enabled", havingValue = "true")
public class CardGatewayClient {

    private static final Logger log = LoggerFactory.getLogger(CardGatewayClient.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Set<String> REFUSALS_409 = Set.of("DECLINED", "INSUFFICIENT_FUNDS",
            "CAPTURE_DEADLINE_PASSED", "NOT_AUTHORIZED", "NOT_VOIDABLE", "NOT_CAPTURED", "REFUND_EXCEEDS_CHARGE",
            "KEY_TOMBSTONED");
    private static final Pattern CODE = Pattern.compile("[A-Z0-9_]{1,64}");

    private final String baseUrl;
    private final String serviceKey;
    private final Duration deadline;
    private final MeterRegistry meters;
    private final HttpClient http;

    @Autowired
    CardGatewayClient(@Value("${ledger.gateway.url}") String baseUrl,
                      @Value("${ledger.gateway.service-key}") String serviceKey,
                      @Value("${ledger.gateway.connect-timeout-ms:500}") long connectMillis,
                      @Value("${ledger.gateway.read-timeout-ms:3000}") long readMillis,
                      MeterRegistry meters) {
        this(baseUrl, serviceKey, Duration.ofMillis(connectMillis), Duration.ofMillis(readMillis), meters);
    }

    CardGatewayClient(String baseUrl, String serviceKey, Duration connect, Duration read, MeterRegistry meters) {
        // Checked here: the HTTP client would quote a bad value in its exception.
        if (!serviceKey.matches("[!-~]+")) {
            throw new IllegalStateException("LEDGER_GATEWAY_SERVICE_KEY must be printable ASCII without spaces");
        }
        this.baseUrl = baseUrl.replaceAll("/+$", "");
        this.serviceKey = serviceKey;
        this.deadline = connect.plus(read);
        this.meters = meters;
        this.http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(connect).build();
    }

    public GatewayResult authorize(String key, String token, long amountMinor, String currency, Instant captureBy) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("token", token);
        body.put("amountMinor", amountMinor);
        body.put("currency", currency);
        body.put("captureBy", captureBy.toString());
        return perform(key, "/v1/charges", body, "AUTHORIZED");
    }

    public GatewayResult capture(String key, UUID chargeId) {
        return perform(key, "/v1/charges/" + chargeId + "/capture", null, "CAPTURED");
    }

    public GatewayResult voidCharge(String key, UUID chargeId) {
        return perform(key, "/v1/charges/" + chargeId + "/void", null, "VOIDED");
    }

    public GatewayResult refund(String key, UUID chargeId, long amountMinor) {
        return perform(key, "/v1/charges/" + chargeId + "/refunds", Map.of("amountMinor", amountMinor), "REFUNDED");
    }

    /** What is recorded under the key. Nothing recorded is {@code Unknown}: it may still be on its way. */
    public GatewayResult operation(String key) {
        return byKey("GET", key, "");
    }

    /** Settles the key: if nothing happened, nothing can happen any more ({@code TOMBSTONED}). */
    public GatewayResult resolve(String key) {
        return byKey("POST", key, "/resolve");
    }

    private GatewayResult perform(String key, String path, Map<String, Object> body, String done) {
        HttpResponse<String> response;
        try {
            response = send("POST", path, key, body == null ? null : JSON.writeValueAsString(body));
        } catch (NoAnswer e) {
            return unanswered(key, e);
        }
        JsonNode answer = parse(response.body());
        int status = response.statusCode();
        String code = answer.path("code").asString("");
        if (status == 200) {
            return outcome(key, answer, done);
        }
        if ((status == 409 && REFUSALS_409.contains(code)) || (status == 422 && "INVALID_TOKEN".equals(code))) {
            return new GatewayResult.Refused(code);
        }
        return unexpected(key, status, code);
    }

    private GatewayResult byKey(String method, String key, String suffix) {
        HttpResponse<String> response;
        try {
            response = send(method, "/v1/operations/by-key/" + key + suffix, null, null);
        } catch (NoAnswer e) {
            return unanswered(key, e);
        }
        JsonNode answer = parse(response.body());
        int status = response.statusCode();
        String code = answer.path("code").asString("");
        if (status == 404 && "GET".equals(method) && "NOT_FOUND".equals(code)) {
            return new GatewayResult.Unknown("nothing recorded under the key yet");
        }
        if (status != 200) {
            return unexpected(key, status, code);
        }
        JsonNode recorded = answer.path("response");
        return switch (answer.path("status").asString("")) {
            case "SUCCEEDED" -> outcome(key, recorded, doneBy(key));
            case "REFUSED" -> {
                String refusal = recorded.has("declineCode")
                        ? recorded.path("declineCode").asString("") : recorded.path("code").asString("");
                yield CODE.matcher(refusal).matches()
                        ? new GatewayResult.Refused(refusal) : unexpected(key, status, refusal);
            }
            case "TOMBSTONED" -> new GatewayResult.Refused("TOMBSTONED");
            default -> unexpected(key, status, code);
        };
    }

    /** The status a success of this key's operation leaves behind. */
    private static String doneBy(String key) {
        String[] parts = key.split(":");
        return switch (parts.length > 1 ? parts[1] : "") {
            case "authorize" -> "AUTHORIZED";
            case "capture" -> "CAPTURED";
            case "void" -> "VOIDED";
            default -> "REFUNDED";
        };
    }

    /** A 200 body: the charge as the operation left it. A declined authorization is one too. */
    private GatewayResult outcome(String key, JsonNode answer, String done) {
        String status = answer.path("status").asString("");
        if ("DECLINED".equals(status)) {
            String declineCode = answer.path("declineCode").asString("");
            return new GatewayResult.Refused(CODE.matcher(declineCode).matches() ? declineCode : "DECLINED");
        }
        boolean refunded = "REFUNDED".equals(done) && answer.has("refundedMinor");
        if (!refunded && !done.equals(status)) {
            return unexpected(key, 200, status);
        }
        try {
            return new GatewayResult.Ok(UUID.fromString(answer.path("chargeId").asString("")), done);
        } catch (IllegalArgumentException e) {
            return unexpected(key, 200, "no charge id");
        }
    }

    private static final class NoAnswer extends Exception {
        private NoAnswer(Throwable cause) {
            super(cause.getClass().getSimpleName(), cause, false, false);
        }
    }

    private HttpResponse<String> send(String method, String path, String key, String body) throws NoAnswer {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("the card gateway must not be called inside a transaction");
        }
        CompletableFuture<HttpResponse<String>> response = null;
        try {
            HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(baseUrl + path))
                    .header("X-Sim-Service-Key", serviceKey)
                    .method(method, body == null
                            ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
            if (key != null) {
                request.header("Idempotency-Key", key);
            }
            if (body != null) {
                request.header("Content-Type", "application/json");
            }
            response = http.sendAsync(request.build(), HttpResponse.BodyHandlers.ofString());
            // A limit on the whole exchange: a gateway that trickles its answer is cut off too.
            return response.get(deadline.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            throw new NoAnswer(e);
        } catch (ExecutionException e) {
            throw new NoAnswer(e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new NoAnswer(e);
        } finally {
            if (response != null) {
                response.cancel(true);
            }
        }
    }

    private static JsonNode parse(String body) {
        try {
            return JSON.readTree(body);
        } catch (JacksonException e) {
            return JSON.missingNode();
        }
    }

    private static GatewayResult unanswered(String key, NoAnswer e) {
        log.warn("No answer from the card gateway for {}: {}", key, e.getMessage());
        return new GatewayResult.Unknown(e.getMessage());
    }

    /** A 5xx is a fault of the gateway; any other surprise means the request or this code is wrong. */
    private GatewayResult unexpected(String key, int status, String code) {
        String shown = CODE.matcher(code).matches() ? code : "-";
        if (status >= 500) {
            log.warn("The card gateway failed for {}: {} {}", key, status, shown);
        } else {
            meters.counter("seatflow_alert_total", "code", "GATEWAY_REQUEST_REJECTED").increment();
            log.error("alert=GATEWAY_REQUEST_REJECTED the card gateway answered {} {} for {}; the outcome is "
                    + "treated as unknown", status, shown, key);
        }
        return new GatewayResult.Unknown(status + " " + shown);
    }
}
