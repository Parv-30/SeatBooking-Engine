package com.ledger.ledgerservice.provider;

import com.ledger.ledgerservice.merchant.ProviderError;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * The body of {@code POST /v1/payments}.
 *
 * <p>{@link #parse} checks only what identifies the request (reference, amount, currency, method
 * type): an idempotent replay is answered before anything else is looked at. What it cannot read of
 * the other fields is left null and refused when a new payment is to be created.
 *
 * @param captureBy null if absent or not a time
 * @param metadata  empty if absent, null if it is not an object of text values
 */
public record CreatePaymentRequest(String reference, long amountMinor, String currency, Method method,
                                   Instant captureBy, Map<String, String> metadata) {

    public record Method(String type, String cardToken) {

        /** The token is not for logs. */
        @Override
        public String toString() {
            return "Method[type=" + type + "]";
        }
    }

    /** Path safe, so that every payment can be read and resolved by its reference. */
    private static final Pattern REFERENCE = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._:-]{0,254}");
    /** Ten crore rupees: far above any booking, far below what would overflow a balance. */
    static final long MAX_AMOUNT_MINOR = 10_000_000_000L;
    private static final Instant LATEST_CAPTURE_BY = Instant.parse("9999-12-31T00:00:00Z");
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            // A repeated key is refused: the last value would silently replace the first.
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build();

    static boolean isReference(String value) {
        return value != null && REFERENCE.matcher(value).matches();
    }

    static ProviderError invalid() {
        return new ProviderError(400, "INVALID_REQUEST");
    }

    /** The body as JSON, read as strictly as every request of this API. */
    static JsonNode json(String body) {
        try {
            return JSON.readTree(body == null ? "" : body);
        } catch (JacksonException e) {
            throw invalid();
        }
    }

    static CreatePaymentRequest parse(String body) {
        JsonNode root = json(body);
        String reference = text(root, "reference");
        long amountMinor = amount(root);
        JsonNode method = root.path("method");
        if (!isReference(reference) || !"INR".equals(text(root, "currency"))
                || !"CARD".equals(text(method, "type"))) {
            throw invalid();
        }
        return new CreatePaymentRequest(reference, amountMinor, "INR",
                new Method("CARD", text(method, "cardToken")), time(text(root, "captureBy")),
                textMap(root.path("metadata")));
    }

    /** {@code amountMinor}, a whole number as written: 1.5, 1.0, 1e3 and "1" are refused, never rounded. */
    static long amount(JsonNode root) {
        JsonNode amount = root.path("amountMinor");
        if (!amount.isIntegralNumber() || !amount.canConvertToLong()
                || amount.longValue() <= 0 || amount.longValue() > MAX_AMOUNT_MINOR) {
            throw invalid();
        }
        return amount.longValue();
    }

    static String text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isString() ? value.stringValue() : null;
    }

    private static Instant time(String value) {
        if (value == null) {
            return null;
        }
        try {
            Instant time = Instant.parse(value);
            return time.isAfter(LATEST_CAPTURE_BY) ? null : time;
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    static Map<String, String> textMap(JsonNode node) {
        if (node.isMissingNode() || node.isNull()) {
            return Map.of();
        }
        if (!node.isObject()) {
            return null;
        }
        Map<String, String> map = new LinkedHashMap<>();
        for (Map.Entry<String, JsonNode> entry : node.properties()) {
            if (!entry.getValue().isString()) {
                return null;
            }
            map.put(entry.getKey(), entry.getValue().stringValue());
        }
        return map;
    }
}
