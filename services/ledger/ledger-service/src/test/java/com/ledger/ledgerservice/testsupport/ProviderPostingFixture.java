package com.ledger.ledgerservice.testsupport;

import com.ledger.ledgerservice.api.dto.CreateTransactionRequest;
import com.ledger.ledgerservice.service.IdempotencyHasher;
import com.ledger.ledgerservice.service.PostingOptions;
import com.ledger.ledgerservice.service.TransactionPoster;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.UUID;

/** Posts card charges and refunds the way the provider service does: in-process, via the poster. */
public record ProviderPostingFixture(TransactionPoster poster, IdempotencyHasher hasher, JdbcTemplate jdbc) {

    public static final String CLEARING = "external-clearing-INR";
    public static final String REVENUE = "merchant-seatflow-revenue-INR";

    public UUID charge(long amountMinor) {
        String id = UUID.randomUUID().toString();
        return post(CLEARING, REVENUE, amountMinor, "CHARGE", "pay:" + id,
                PostingOptions.charging("booking-" + id, "{\"bookingId\":\"booking-" + id + "\"}"));
    }

    public UUID refund(UUID chargeTxnId, long amountMinor, String key) {
        return post(REVENUE, CLEARING, amountMinor, "REFUND", key,
                PostingOptions.refunding(chargeTxnId, "refund-ref-" + key, "{\"correlationId\":\"c-1\"}"));
    }

    public UUID post(String debit, String credit, long amountMinor, String type, String key, PostingOptions options) {
        var request = new CreateTransactionRequest(debit, credit, amountMinor, "INR", type, type);
        String hash = hasher.hash(debit, credit, amountMinor, "INR", type);
        return poster.postInTransaction(request, key, hash, options).transactionId();
    }

    public long balance(String accountRef) {
        return jdbc.queryForObject("SELECT balance_minor FROM accounts WHERE account_ref = ?", Long.class, accountRef);
    }

    public long refundedMinor(UUID transactionId) {
        return jdbc.queryForObject("SELECT refunded_minor FROM transactions WHERE id = ?", Long.class, transactionId);
    }

    public String status(UUID transactionId) {
        return jdbc.queryForObject("SELECT status FROM transactions WHERE id = ?", String.class, transactionId);
    }

    public int refundsOf(UUID chargeTxnId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM transactions WHERE refund_of_transaction_id = ?",
                Integer.class, chargeTxnId);
    }

    public int reversalsOf(UUID transactionId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM transactions WHERE reversal_of_transaction_id = ?",
                Integer.class, transactionId);
    }
}
