package com.ledger.ledgerservice.provider;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;

/**
 * What makes two requests under one idempotency key the same. The card token and the metadata are
 * not part of it. No hashed field can contain the separator.
 */
final class RequestHash {

    private RequestHash() {
    }

    static String payment(CreatePaymentRequest r) {
        return sha256Hex(String.join("\n", "payment", r.reference(), Long.toString(r.amountMinor()),
                r.currency(), r.method().type()));
    }

    static String refund(String reference, long amountMinor, UUID paymentId) {
        return sha256Hex(String.join("\n", "refund", reference, Long.toString(amountMinor), paymentId.toString()));
    }

    private static String sha256Hex(String value) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }
}
