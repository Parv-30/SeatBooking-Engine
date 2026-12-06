package com.ledger.gatewaysimulator.domain;

import jakarta.persistence.*;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "external_withdrawals")
public class ExternalWithdrawal {

    public static final String EXTERNAL_CLEARING_PREFIX = "external-clearing-";

    @Id
    private UUID id;

    /**
     * Optimistic-lock version (M22). A wrapper type so a freshly constructed entity has a
     * {@code null} version and Spring Data treats it as new (persist, not merge).
     */
    @Version
    @Column(name = "version", nullable = false)
    private Long version;

    @Column(name = "source_transaction_id", nullable = false, unique = true)
    private UUID sourceTransactionId;

    @Column(name = "account_ref", nullable = false)
    private String accountRef;

    /** The clearing account the original withdrawal credited; the reversal debits it (H13). */
    @Column(name = "clearing_account_ref")
    private String clearingAccountRef;

    @Column(name = "amount_minor", nullable = false)
    private long amountMinor;

    @JdbcTypeCode(SqlTypes.CHAR)
    @Column(nullable = false, columnDefinition = "char(3)")
    private String currency;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private WithdrawalStatus status;

    @Column(name = "submitted_at", nullable = false)
    private Instant submittedAt;

    @Column(name = "resolved_at")
    private Instant resolvedAt;

    @Column(name = "reversal_transaction_id")
    private UUID reversalTransactionId;

    protected ExternalWithdrawal() {
    }

    public ExternalWithdrawal(UUID id, UUID sourceTransactionId, String accountRef, long amountMinor,
                               String currency) {
        this(id, sourceTransactionId, accountRef, EXTERNAL_CLEARING_PREFIX + currency, amountMinor, currency);
    }

    public ExternalWithdrawal(UUID id, UUID sourceTransactionId, String accountRef, String clearingAccountRef,
                               long amountMinor, String currency) {
        this.id = id;
        this.sourceTransactionId = sourceTransactionId;
        this.accountRef = accountRef;
        this.clearingAccountRef = clearingAccountRef;
        this.amountMinor = amountMinor;
        this.currency = currency;
        this.status = WithdrawalStatus.SUBMITTED;
        this.submittedAt = Instant.now();
    }

    public UUID getId() { return id; }
    public Long getVersion() { return version; }
    public UUID getSourceTransactionId() { return sourceTransactionId; }
    public String getAccountRef() { return accountRef; }
    public long getAmountMinor() { return amountMinor; }
    public String getCurrency() { return currency; }
    public WithdrawalStatus getStatus() { return status; }
    public Instant getSubmittedAt() { return submittedAt; }
    public Instant getResolvedAt() { return resolvedAt; }
    public UUID getReversalTransactionId() { return reversalTransactionId; }

    /** Rows created before V2 have no stored clearing ref; they were always the currency's own. */
    public String getClearingAccountRef() {
        return clearingAccountRef != null ? clearingAccountRef : EXTERNAL_CLEARING_PREFIX + currency;
    }

    /** True for a FAILED / TIMED_OUT row whose compensating reversal has not been posted yet. */
    public boolean isAwaitingReversal() {
        return (status == WithdrawalStatus.FAILED || status == WithdrawalStatus.TIMED_OUT)
                && reversalTransactionId == null;
    }

    public void markConfirmed() {
        requireStatus(WithdrawalStatus.SUBMITTED);
        this.status = WithdrawalStatus.CONFIRMED;
        this.resolvedAt = Instant.now();
    }

    public void markFailed() {
        requireStatus(WithdrawalStatus.SUBMITTED);
        this.status = WithdrawalStatus.FAILED;
        this.resolvedAt = Instant.now();
    }

    public void markTimedOut() {
        requireStatus(WithdrawalStatus.SUBMITTED);
        this.status = WithdrawalStatus.TIMED_OUT;
        this.resolvedAt = Instant.now();
    }

    public void markReversed(UUID reversalTransactionId) {
        if (!isAwaitingReversal()) {
            throw new IllegalStateException("Withdrawal " + id + " cannot be reversed from status " + status
                    + " (reversalTransactionId=" + this.reversalTransactionId + ")");
        }
        this.status = WithdrawalStatus.REVERSED;
        this.reversalTransactionId = reversalTransactionId;
    }

    private void requireStatus(WithdrawalStatus expected) {
        if (status != expected) {
            throw new IllegalStateException("Withdrawal " + id + " is " + status + ", expected " + expected);
        }
    }
}
