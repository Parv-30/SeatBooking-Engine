package dev.seatflow.payment.provider;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** The provider's payment object and the create request (RFC 0002 section 9.2). */
public final class ProviderModels {

    private ProviderModels() {
    }

    /**
     * A provider payment as the merchant API returns it. {@code status} is the provider's own word
     * ({@code succeeded}, {@code failed}, {@code processing}), kept as text so an unknown one is visible.
     */
    public record ProviderPayment(UUID paymentId, String reference, String status, long amountMinor, String currency,
                                  UUID ledgerTransactionId, String failureCode, boolean attention) {
    }

    /** A provider refund as the merchant API returns it; {@code status} is the provider's own word. */
    public record ProviderRefund(UUID refundId, UUID paymentId, String reference, String status, long amountMinor,
                                 String currency, UUID ledgerTransactionId, String failureCode, boolean attention) {
    }

    /** A provider payment as the admin's read shows it; no card data, the method is not read. */
    public record PaymentReport(UUID paymentId, String status, long amountMinor, String currency, long refundedMinor,
                                UUID ledgerTransactionId, String failureCode, boolean attention) {
    }

    /**
     * One ledger posting of {@code GET /v1/reports/transactions}. The report gives one amount per posting; the debit
     * and credit lines on each account are not part of the public API.
     */
    public record Posting(UUID ledgerTransactionId, String type, long amountMinor, String currency, String createdAt) {
    }

    /** A posting with the reference and provider payment it belongs to, to pick out one booking's. */
    public record Listed(String reference, UUID paymentId, Posting posting) {
    }

    /** One page of postings, oldest first; {@code next} is null on the last page. */
    public record PostingPage(List<Listed> items, String next) {
    }

    /** The body of {@code POST /v1/payments}. The card token is opaque and never leaves {@code toString}. */
    public record CreateProviderPayment(String reference, long amountMinor, String currency, String cardToken,
                                        Instant captureBy, Map<String, String> metadata) {

        @Override
        public String toString() {
            return "CreateProviderPayment[reference=" + reference + ", amountMinor=" + amountMinor + "]";
        }
    }
}
