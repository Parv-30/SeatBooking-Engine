package com.ledger.ledgerservice.provider;

import com.ledger.ledgerservice.provider.ProviderPaymentMachine.Status;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** {@code provider_payment} and {@code reference_tombstone}. */
@Repository
@ConditionalOnProperty(name = "ledger.merchant.enabled", havingValue = "true")
public class PaymentStore {

    public record ProviderPayment(UUID paymentId, String merchantId, String requestHash, String reference,
                                  long amountMinor, String currency, Status status, String failureCode,
                                  UUID ledgerTransactionId, String authVoidStatus, long refundedMinor,
                                  String metadataJson) {

        /** A void was given up on and waits for a person. */
        public boolean attention() {
            return status == Status.VOID_ESCALATED || "ESCALATED".equals(authVoidStatus);
        }
    }

    /** What the card and void steps of a payment work from. */
    record Card(UUID paymentId, Status status, String token, long amountMinor, String currency, Instant captureBy,
                UUID chargeId, int authorizeAttempt, int captureAttempt, String authVoidStatus, String voidMode,
                int voidAttempt) {

        /** The token is not for logs. */
        @Override
        public String toString() {
            return "Card[paymentId=" + paymentId + ", status=" + status + "]";
        }
    }

    /** The posting found under a payment's ledger key. */
    record Posting(UUID transactionId, String status, String reference, Long chargedMinor) {
    }

    private static final String COLUMNS = "payment_id, merchant_id, request_hash, reference, amount_minor, currency, "
            + "status, failure_code, ledger_transaction_id, auth_void_status, refunded_minor, metadata::text AS metadata";

    private static final RowMapper<ProviderPayment> PAYMENT = (rs, row) -> new ProviderPayment(
            rs.getObject("payment_id", UUID.class), rs.getString("merchant_id"), rs.getString("request_hash"),
            rs.getString("reference"), rs.getLong("amount_minor"), rs.getString("currency"),
            Status.valueOf(rs.getString("status")), rs.getString("failure_code"),
            rs.getObject("ledger_transaction_id", UUID.class), rs.getString("auth_void_status"),
            rs.getLong("refunded_minor"), rs.getString("metadata"));

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final JdbcTemplate jdbc;

    public PaymentStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Serializes everyone who creates or tombstones this reference until the transaction ends. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void lockReference(String merchantId, String kind, String reference) {
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", rs -> null,
                String.join("\n", merchantId, kind, reference));
    }

    public Instant now() {
        return jdbc.queryForObject("SELECT now()", OffsetDateTime.class).toInstant();
    }

    public Optional<ProviderPayment> find(String merchantId, UUID paymentId) {
        return one("merchant_id = ? AND payment_id = ?", merchantId, paymentId);
    }

    public Optional<ProviderPayment> findByKey(String merchantId, String idempotencyKey) {
        return one("merchant_id = ? AND idempotency_key = ?", merchantId, idempotencyKey);
    }

    public Optional<ProviderPayment> findByReference(String merchantId, String reference) {
        return one("merchant_id = ? AND reference = ?", merchantId, reference);
    }

    /** The row, locked until the transaction ends. Every status change takes this lock first. */
    @Transactional(propagation = Propagation.MANDATORY)
    public ProviderPayment lock(UUID paymentId) {
        return jdbc.queryForObject("SELECT " + COLUMNS + " FROM provider_payment WHERE payment_id = ? FOR UPDATE",
                PAYMENT, paymentId);
    }

    /**
     * Writes a state machine decision, only if the status is still the one it was made from. In the
     * transaction that locked the row and decided; the attempt count starts again.
     *
     * @return false if the status had changed
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean move(UUID id, Status from, Status to, String failureCode, UUID ledgerTxnId) {
        if (to == Status.FAILED && failureCode == null) {
            throw new IllegalArgumentException("a failed payment needs a failure code");
        }
        return jdbc.update("UPDATE provider_payment SET status = ?, failure_code = ?, "
                        + "ledger_transaction_id = COALESCE(?, ledger_transaction_id), attempts = 0, "
                        + "updated_at = now() "
                        + "WHERE payment_id = ? AND status = ?",
                to.name(), failureCode, ledgerTxnId, id, from.name()) == 1;
    }

    /** @return empty if the idempotency key or the reference is already taken */
    Optional<ProviderPayment> insertProcessing(String merchantId, String idempotencyKey, String requestHash,
                                               CreatePaymentRequest r) {
        return jdbc.query("INSERT INTO provider_payment (payment_id, merchant_id, idempotency_key, request_hash, "
                        + "reference, amount_minor, currency, card_token, capture_by, status, metadata, next_attempt_at) "
                        // The request that creates the payment drives it first; the sweep takes over later.
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'PROCESSING', ?::jsonb, now() + interval '10 seconds') "
                        + "ON CONFLICT DO NOTHING RETURNING " + COLUMNS,
                PAYMENT, UUID.randomUUID(), merchantId, idempotencyKey, requestHash, r.reference(), r.amountMinor(),
                r.currency(), r.method().cardToken(), r.captureBy().atOffset(ZoneOffset.UTC),
                JSON.writeValueAsString(r.metadata())).stream().findFirst();
    }

    Card card(UUID paymentId) {
        return jdbc.queryForObject("SELECT payment_id, status, card_token, amount_minor, currency, capture_by, "
                        + "gateway_charge_id, authorize_attempt, capture_attempt, auth_void_status, void_mode, "
                        + "void_attempt "
                        + "FROM provider_payment WHERE payment_id = ?",
                (rs, row) -> new Card(rs.getObject("payment_id", UUID.class), Status.valueOf(rs.getString("status")),
                        rs.getString("card_token"), rs.getLong("amount_minor"), rs.getString("currency"),
                        rs.getObject("capture_by", OffsetDateTime.class).toInstant(),
                        rs.getObject("gateway_charge_id", UUID.class), rs.getInt("authorize_attempt"),
                        rs.getInt("capture_attempt"), rs.getString("auth_void_status"), rs.getString("void_mode"),
                        rs.getInt("void_attempt")),
                paymentId);
    }

    void storeCharge(UUID paymentId, UUID chargeId) {
        jdbc.update("UPDATE provider_payment SET gateway_charge_id = ?, attempts = 0, updated_at = now() "
                + "WHERE payment_id = ? AND gateway_charge_id IS NULL", chargeId, paymentId);
    }

    /** The void owed for an authorization of a failed payment; null if none is owed. */
    void authVoid(UUID paymentId, String authVoidStatus) {
        jdbc.update("UPDATE provider_payment SET auth_void_status = ?, updated_at = now() WHERE payment_id = ?",
                authVoidStatus, paymentId);
    }

    /** The next void or void-refund goes under a new key. Only after the last one was refused. */
    void nextVoidAttempt(UUID paymentId) {
        jdbc.update("UPDATE provider_payment SET void_attempt = void_attempt + 1, updated_at = now() "
                + "WHERE payment_id = ?", paymentId);
    }

    /** How the money of a reopened void goes back; it is due at once. */
    void voidMode(UUID paymentId, String mode) {
        jdbc.update("UPDATE provider_payment SET void_mode = ?, next_attempt_at = now(), updated_at = now() "
                + "WHERE payment_id = ?", mode, paymentId);
    }

    /**
     * Counts a step that got nowhere and puts the next one off: 500 ms doubling up to the cap, less
     * up to 25% of jitter. Nothing changes if the payment has left the status meanwhile.
     *
     * @return the attempts counted in this status, or 0
     */
    int backOff(UUID paymentId, Status status, Duration cap, double random) {
        return jdbc.queryForList("UPDATE provider_payment SET attempts = attempts + 1, next_attempt_at = now() "
                        + "+ make_interval(secs => LEAST(0.5 * power(2, LEAST(attempts, 20)), ?) * ?) "
                        + "WHERE payment_id = ? AND status = ? RETURNING attempts",
                Integer.class, (double) cap.toSeconds(), 1 - 0.25 * random, paymentId, status.name())
                .stream().findFirst().orElse(0);
    }

    void makeDue(UUID paymentId) {
        jdbc.update("UPDATE provider_payment SET next_attempt_at = now() WHERE payment_id = ?", paymentId);
    }

    /**
     * Takes unfinished card payments and owed voids that are due. A claim puts the next one 30 seconds ahead (the
     * lease), so a worker that dies leaves the payment to be claimed again.
     */
    List<UUID> claimDue(int limit) {
        // MATERIALIZED: as a plain IN (...) subquery the planner may run it again and claim past the limit.
        return jdbc.queryForList("""
                WITH due AS MATERIALIZED (
                    SELECT payment_id FROM provider_payment
                     -- the predicate of provider_payment_due_idx
                     WHERE (status IN ('PROCESSING', 'CAPTURED', 'VOID_PENDING')
                            OR (status = 'FAILED' AND auth_void_status IN ('PENDING', 'ESCALATED')))
                       AND next_attempt_at <= now()
                     ORDER BY next_attempt_at LIMIT ? FOR UPDATE SKIP LOCKED)
                UPDATE provider_payment p SET next_attempt_at = now() + interval '30 seconds'
                  FROM due WHERE p.payment_id = due.payment_id
                RETURNING p.payment_id
                """, UUID.class, limit);
    }

    boolean tombstoned(String merchantId, String kind, String reference) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM reference_tombstone "
                + "WHERE merchant_id = ? AND kind = ? AND reference = ?)", Boolean.class, merchantId, kind, reference));
    }

    void tombstone(String merchantId, String kind, String reference) {
        jdbc.update("INSERT INTO reference_tombstone (merchant_id, kind, reference) VALUES (?, ?, ?) "
                + "ON CONFLICT DO NOTHING", merchantId, kind, reference);
    }

    /** Read from {@code transactions} itself: the ledger, not the payment row, says what was posted. */
    Optional<Posting> postedUnder(String ledgerKey) {
        return jdbc.query("SELECT id, status, reference, charged_minor FROM transactions WHERE idempotency_key = ?",
                (rs, row) -> new Posting(rs.getObject("id", UUID.class), rs.getString("status"),
                        rs.getString("reference"), rs.getObject("charged_minor", Long.class)),
                ledgerKey).stream().findFirst();
    }

    private Optional<ProviderPayment> one(String where, Object... args) {
        return jdbc.query("SELECT " + COLUMNS + " FROM provider_payment WHERE " + where, PAYMENT, args)
                .stream().findFirst();
    }
}
