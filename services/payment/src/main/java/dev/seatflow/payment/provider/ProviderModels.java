package dev.seatflow.payment.provider;

import java.time.Instant;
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

    /** The body of {@code POST /v1/payments}. The card token is opaque and never leaves {@code toString}. */
    public record CreateProviderPayment(String reference, long amountMinor, String currency, String cardToken,
                                        Instant captureBy, Map<String, String> metadata) {

        @Override
        public String toString() {
            return "CreateProviderPayment[reference=" + reference + ", amountMinor=" + amountMinor + "]";
        }
    }
}
