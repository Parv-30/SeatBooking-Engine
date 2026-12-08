package com.ledger.ledgerservice.provider;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * {@code provider_refund}, and the two columns of {@code provider_payment} that hold its cap:
 * {@code refund_reserved_minor} (refunds not finished) and {@code refunded_minor} (posted). Rows are
 * locked in the order refund, then (through the poster) accounts and the charge, then the payment.
 */
@Repository
@ConditionalOnProperty(name = "ledger.merchant.enabled", havingValue = "true")
public class RefundStore {

    enum Status { PROCESSING, SUCCEEDED, FAILED, ESCALATED }

    /**
     * @param cardRefunded       the card network has returned the money
     * @param cardAttemptRefused the key of {@code cardAttempt} was definitively refused
     */
    record Refund(UUID refundId, String merchantId, UUID paymentId, String requestHash, String reference,
                  long amountMinor, String currency, Status status, boolean cardRefunded, int cardAttempt,
                  boolean cardAttemptRefused, UUID ledgerTransactionId, String failureCode, String metadataJson) {
    }

    /** One side of a ledger transaction. */
    record Entry(String direction, String accountRef, long amountMinor, String currency) {
    }

    private static final String SELECT = "SELECT r.refund_id, r.merchant_id, r.payment_id, r.request_hash, "
            + "r.reference, r.amount_minor, p.currency, r.status, r.card_refunded, r.card_attempt, "
            + "r.card_attempt_refused, r.ledger_transaction_id, r.failure_code, r.metadata::text AS metadata "
            + "FROM provider_refund r JOIN provider_payment p ON p.payment_id = r.payment_id ";

    private static final RowMapper<Refund> REFUND = (rs, row) -> new Refund(
            rs.getObject("refund_id", UUID.class), rs.getString("merchant_id"),
            rs.getObject("payment_id", UUID.class), rs.getString("request_hash"), rs.getString("reference"),
            rs.getLong("amount_minor"), rs.getString("currency"), Status.valueOf(rs.getString("status")),
            rs.getBoolean("card_refunded"), rs.getInt("card_attempt"), rs.getBoolean("card_attempt_refused"),
            rs.getObject("ledger_transaction_id", UUID.class), rs.getString("failure_code"), rs.getString("metadata"));

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final JdbcTemplate jdbc;

    public RefundStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    Optional<Refund> find(String merchantId, UUID refundId) {
        return one("r.merchant_id = ? AND r.refund_id = ?", merchantId, refundId);
    }

    Optional<Refund> findByKey(String merchantId, String idempotencyKey) {
        return one("r.merchant_id = ? AND r.idempotency_key = ?", merchantId, idempotencyKey);
    }

    Optional<Refund> findByReference(String merchantId, String reference) {
        return one("r.merchant_id = ? AND r.reference = ?", merchantId, reference);
    }

    Refund get(UUID refundId) {
        return jdbc.queryForObject(SELECT + "WHERE r.refund_id = ?", REFUND, refundId);
    }

    /** The row, locked until the transaction ends. Every change of a refund takes this lock first. */
    @Transactional(propagation = Propagation.MANDATORY)
    Refund lock(UUID refundId) {
        return jdbc.queryForObject(SELECT + "WHERE r.refund_id = ? FOR UPDATE OF r", REFUND, refundId);
    }

    void insert(UUID refundId, String merchantId, UUID paymentId, String idempotencyKey, String requestHash,
                String reference, long amountMinor, Map<String, String> metadata) {
        // The request that creates the refund drives it first; the sweep takes over later.
        jdbc.update("INSERT INTO provider_refund (refund_id, merchant_id, payment_id, idempotency_key, request_hash, "
                        + "reference, amount_minor, status, metadata, next_attempt_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, 'PROCESSING', ?::jsonb, now() + interval '10 seconds')",
                refundId, merchantId, paymentId, idempotencyKey, requestHash, reference, amountMinor,
                JSON.writeValueAsString(metadata));
    }

    /**
     * Reserves room under the payment's cap, in one conditional update, so that concurrent refunds
     * cannot together exceed it.
     *
     * @return false if the payment is not {@code SUCCEEDED} or the amount does not fit
     */
    @Transactional(propagation = Propagation.MANDATORY)
    boolean reserve(UUID paymentId, long amountMinor) {
        return jdbc.update("UPDATE provider_payment SET refund_reserved_minor = refund_reserved_minor + ?, "
                        + "updated_at = now() WHERE payment_id = ? AND status = 'SUCCEEDED' "
                        + "AND refund_reserved_minor + refunded_minor + ? <= amount_minor",
                amountMinor, paymentId, amountMinor) == 1;
    }

    /** What a new refund of the payment could still take. */
    long remaining(UUID paymentId) {
        return jdbc.queryForObject("SELECT amount_minor - refund_reserved_minor - refunded_minor "
                + "FROM provider_payment WHERE payment_id = ?", Long.class, paymentId);
    }

    /** Gives a reservation back: the card refused, so nothing moved. */
    @Transactional(propagation = Propagation.MANDATORY)
    void release(UUID paymentId, long amountMinor) {
        requireOne(jdbc.update("UPDATE provider_payment SET refund_reserved_minor = refund_reserved_minor - ?, "
                        + "updated_at = now() WHERE payment_id = ? AND refund_reserved_minor >= ?",
                amountMinor, paymentId, amountMinor), paymentId);
    }

    /** A reservation becomes refunded money, in the transaction of its posting. */
    @Transactional(propagation = Propagation.MANDATORY)
    void settle(UUID paymentId, long amountMinor) {
        requireOne(jdbc.update("UPDATE provider_payment SET refund_reserved_minor = refund_reserved_minor - ?, "
                        + "refunded_minor = refunded_minor + ?, updated_at = now() "
                        + "WHERE payment_id = ? AND refund_reserved_minor >= ?",
                amountMinor, amountMinor, paymentId, amountMinor), paymentId);
    }

    /** The card step goes on under a new key. Only the first caller after a refusal moves it. */
    void nextCardAttempt(UUID refundId) {
        jdbc.update("UPDATE provider_refund SET card_attempt = card_attempt + 1, card_attempt_refused = false, "
                + "updated_at = now() WHERE refund_id = ? AND status = 'PROCESSING' AND card_attempt_refused "
                + "AND NOT card_refunded", refundId);
    }

    /** The card network returned the money. The attempts of the posting are counted from zero. */
    @Transactional(propagation = Propagation.MANDATORY)
    void cardRefunded(UUID refundId) {
        jdbc.update("UPDATE provider_refund SET card_refunded = true, card_attempt_refused = false, attempts = 0, "
                + "updated_at = now() WHERE refund_id = ?", refundId);
    }

    /** @param refusedKey false if the key stays the one to use */
    @Transactional(propagation = Propagation.MANDATORY)
    void failed(UUID refundId, String failureCode, boolean refusedKey) {
        requireOne(jdbc.update("UPDATE provider_refund SET status = 'FAILED', failure_code = ?, "
                        + "card_attempt_refused = ?, updated_at = now() WHERE refund_id = ? AND status = 'PROCESSING'",
                failureCode, refusedKey, refundId), refundId);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    void succeeded(UUID refundId, UUID ledgerTransactionId) {
        requireOne(jdbc.update("UPDATE provider_refund SET status = 'SUCCEEDED', ledger_transaction_id = ?, "
                        + "updated_at = now() WHERE refund_id = ? AND status = 'PROCESSING'",
                ledgerTransactionId, refundId), refundId);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    void escalated(UUID refundId) {
        requireOne(jdbc.update("UPDATE provider_refund SET status = 'ESCALATED', updated_at = now() "
                + "WHERE refund_id = ? AND status = 'PROCESSING'", refundId), refundId);
    }

    /** Back to {@code PROCESSING} with the attempts at zero, due at once. */
    @Transactional(propagation = Propagation.MANDATORY)
    void reopen(UUID refundId) {
        requireOne(jdbc.update("UPDATE provider_refund SET status = 'PROCESSING', failure_code = NULL, attempts = 0, "
                + "next_attempt_at = now(), updated_at = now() "
                + "WHERE refund_id = ? AND status IN ('FAILED', 'ESCALATED')", refundId), refundId);
    }

    /**
     * Counts a step that got nowhere and puts the next one off: 500 ms doubling up to the cap, less
     * up to 25% of jitter. Nothing changes if the refund is no longer {@code PROCESSING}.
     *
     * @return the attempts counted, or 0
     */
    int backOff(UUID refundId, Duration cap, double random) {
        return jdbc.queryForList("UPDATE provider_refund SET attempts = attempts + 1, next_attempt_at = now() "
                        + "+ make_interval(secs => LEAST(0.5 * power(2, LEAST(attempts, 20)), ?) * ?) "
                        + "WHERE refund_id = ? AND status = 'PROCESSING' RETURNING attempts",
                Integer.class, (double) cap.toSeconds(), 1 - 0.25 * random, refundId)
                .stream().findFirst().orElse(0);
    }

    void makeDue(UUID refundId) {
        jdbc.update("UPDATE provider_refund SET next_attempt_at = now() WHERE refund_id = ?", refundId);
    }

    /** Takes unfinished refunds that are due, with a lease of 30 seconds as for payments. */
    List<UUID> claimDue(int limit) {
        return jdbc.queryForList("""
                WITH due AS MATERIALIZED (
                    SELECT refund_id FROM provider_refund
                     WHERE status = 'PROCESSING' AND next_attempt_at <= now()
                     ORDER BY next_attempt_at LIMIT ? FOR UPDATE SKIP LOCKED)
                UPDATE provider_refund r SET next_attempt_at = now() + interval '30 seconds'
                  FROM due WHERE r.refund_id = due.refund_id
                RETURNING r.refund_id
                """, UUID.class, limit);
    }

    /** The two sides of a ledger transaction, from the ledger itself. */
    List<Entry> entries(UUID transactionId) {
        return jdbc.query("SELECT e.direction, a.account_ref, e.amount_minor, e.currency FROM entries e "
                        + "JOIN accounts a ON a.id = e.account_id WHERE e.transaction_id = ?",
                (rs, row) -> new Entry(rs.getString("direction"), rs.getString("account_ref"),
                        rs.getLong("amount_minor"), rs.getString("currency")),
                transactionId);
    }

    private static void requireOne(int updated, UUID id) {
        if (updated != 1) {
            throw new IllegalStateException("the refund state of " + id + " is not the expected one");
        }
    }

    private Optional<Refund> one(String where, Object... args) {
        return jdbc.query(SELECT + "WHERE " + where, REFUND, args).stream().findFirst();
    }
}
