package com.ledger.ledgerservice.service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import org.springframework.stereotype.Component;

/**
 * Hashes the semantic content of a {@code POST /transactions} request so a reused
 * Idempotency-Key with a different body can be told apart from a genuine retry.
 *
 * <p><b>Current format (v2)</b>, {@link #hash(String, String, long, String, String)}: covers
 * debit ref, credit ref, amount, currency and transactionType. Every field is length-prefixed
 * ({@code <length>:<value>}, with {@code -1:} for null) after a {@code v2} domain tag, so no two
 * different field tuples can encode to the same string -- the old {@code |}-joined format made
 * e.g. refs {@code ("a|b", "c")} and {@code ("a", "b|c")} collide. {@code description} is
 * deliberately NOT hashed: it is free text with no effect on what is posted, and some callers
 * build it per attempt.
 *
 * <p><b>Legacy format (v1)</b>, {@link #legacyHash}: the original {@code |}-joined hash without
 * transactionType. Rows written before this change store a v1 hash, and the stored column is a
 * fixed CHAR(64) with no room for a version prefix. {@code TransactionPoster.replayOrConflict}
 * therefore treats a retry as a replay when the stored hash matches EITHER the v2 hash OR the
 * v1 hash together with an equal stored {@code transaction_type} -- which restores the type
 * check for legacy rows too. New rows always store v2.
 */
@Component
public class IdempotencyHasher {

    public String hash(String debitAccountRef, String creditAccountRef, long amountMinor, String currency,
                        String transactionType) {
        StringBuilder normalized = new StringBuilder("v2");
        appendField(normalized, debitAccountRef);
        appendField(normalized, creditAccountRef);
        appendField(normalized, Long.toString(amountMinor));
        appendField(normalized, currency);
        appendField(normalized, transactionType);
        return sha256Hex(normalized.toString());
    }

    /** The pre-v2 format; only used to recognize retries of rows stored before v2 existed. */
    public String legacyHash(String debitAccountRef, String creditAccountRef, long amountMinor, String currency) {
        return sha256Hex(debitAccountRef + "|" + creditAccountRef + "|" + amountMinor + "|" + currency);
    }

    private static void appendField(StringBuilder sb, String value) {
        if (value == null) {
            sb.append("-1:");
        } else {
            sb.append(value.length()).append(':').append(value);
        }
    }

    private static String sha256Hex(String normalized) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hashBytes = digest.digest(normalized.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : hashBytes) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }
}
