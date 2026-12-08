package com.ledger.ledgerservice.provider;

import com.ledger.ledgerservice.provider.ProviderPaymentMachine.Status;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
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
     * Writes a state machine decision, only if the status is still the one it was made from.
     *
     * @return false if the status had changed
     */
    public boolean move(UUID id, Status from, Status to, String failureCode, UUID ledgerTxnId) {
        if (to == Status.FAILED && failureCode == null) {
            throw new IllegalArgumentException("a failed payment needs a failure code");
        }
        return jdbc.update("UPDATE provider_payment SET status = ?, failure_code = ?, "
                        + "ledger_transaction_id = COALESCE(?, ledger_transaction_id), updated_at = now() "
                        + "WHERE payment_id = ? AND status = ?",
                to.name(), failureCode, ledgerTxnId, id, from.name()) == 1;
    }

    /** @return empty if the idempotency key or the reference is already taken */
    Optional<ProviderPayment> insertProcessing(String merchantId, String idempotencyKey, String requestHash,
                                               CreatePaymentRequest r) {
        return jdbc.query("INSERT INTO provider_payment (payment_id, merchant_id, idempotency_key, request_hash, "
                        + "reference, amount_minor, currency, card_token, capture_by, status, metadata) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'PROCESSING', ?::jsonb) "
                        + "ON CONFLICT DO NOTHING RETURNING " + COLUMNS,
                PAYMENT, UUID.randomUUID(), merchantId, idempotencyKey, requestHash, r.reference(), r.amountMinor(),
                r.currency(), r.method().cardToken(), r.captureBy().atOffset(ZoneOffset.UTC),
                JSON.writeValueAsString(r.metadata())).stream().findFirst();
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
