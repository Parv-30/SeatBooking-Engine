package com.ledger.gatewaysimulator.card;

import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * {@code {objectId}:{operation}:{attemptNo}}. The scope, {@code {objectId}:{operation}}, is what
 * happens at most once and what a tombstone kills. {@code void-refund} is the provider refunding a
 * capture it could not void.
 */
record OperationKey(String value, String objectId, String operation) {

    private static final Pattern FORM = Pattern.compile(
            "([A-Za-z0-9_-]{1,64}):(authorize|capture|void|refund|void-refund):[1-9][0-9]{0,8}");

    static OperationKey parse(String value) {
        if (value == null || value.isBlank()) {
            throw new CardApiException(400, "IDEMPOTENCY_KEY_REQUIRED", "Idempotency-Key is required");
        }
        Matcher parts = FORM.matcher(value);
        if (!parts.matches()) {
            throw invalid();
        }
        return new OperationKey(value, parts.group(1), parts.group(2));
    }

    /** As {@link #parse}, for a route that performs one of {@code operations}. */
    static OperationKey parse(String value, String... operations) {
        OperationKey key = parse(value);
        if (!Set.of(operations).contains(key.operation())) {
            throw invalid();
        }
        return key;
    }

    String scope() {
        return objectId + ":" + operation;
    }

    private static CardApiException invalid() {
        return new CardApiException(400, "INVALID_IDEMPOTENCY_KEY",
                "The key must be {objectId}:{operation}:{attemptNo} for this operation");
    }
}
