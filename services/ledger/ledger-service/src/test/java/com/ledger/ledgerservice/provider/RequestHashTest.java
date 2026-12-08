package com.ledger.ledgerservice.provider;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class RequestHashTest {

    private static final String HASH = "0ed997f387114984dd07ec2c39fad05d7c43ce5c272d95a393a120707c17b446";

    private static CreatePaymentRequest request(long amount, String token, Map<String, String> metadata) {
        return new CreatePaymentRequest("b0000000-0000-4000-8000-000000000001", amount, "INR",
                new CreatePaymentRequest.Method("CARD", token), Instant.parse("2026-12-07T10:00:00Z"), metadata);
    }

    @Test
    void coversReferenceAmountCurrencyAndMethodType() {
        assertThat(RequestHash.payment(request(45000, "tok_0123456789abcdef", Map.of()))).isEqualTo(HASH);
        assertThat(RequestHash.payment(request(45001, "tok_0123456789abcdef", Map.of()))).isNotEqualTo(HASH);
    }

    @Test
    void theTokenAndTheMetadataAreNotPartOfIt() {
        assertThat(RequestHash.payment(request(45000, "tok_fedcba9876543210", Map.of("traceId", "t-1"))))
                .isEqualTo(HASH);
    }
}
