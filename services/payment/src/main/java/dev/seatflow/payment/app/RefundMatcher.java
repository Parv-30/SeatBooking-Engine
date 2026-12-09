package dev.seatflow.payment.app;

import dev.seatflow.payment.provider.ProviderModels.ProviderRefund;
import dev.seatflow.payment.store.RefundWork;
import java.util.Objects;

/**
 * Decides whether a provider refund is the one SeatFlow expects (project-rules.md invariant 2 for money going back): on
 * the provider payment id, the reference, the amount, the currency and the ledger transaction id. Only a clean
 * match settles; anything else is alerted and never applied.
 */
final class RefundMatcher {

    enum Match { MATCHED, WRONG_AMOUNT, OTHER }

    private RefundMatcher() {
    }

    /** True when the object is about this refund at all: same reference, same payment, same provider refund. */
    static boolean ours(RefundWork w, ProviderRefund r) {
        return Objects.equals(w.reference(), r.reference())
                && (w.providerPaymentId() == null || r.paymentId() == null
                || w.providerPaymentId().equals(r.paymentId()))
                && (w.providerRefundId() == null || r.refundId() == null || w.providerRefundId().equals(r.refundId()));
    }

    /** For a {@code succeeded} refund. */
    static Match match(RefundWork w, ProviderRefund r) {
        if (!ours(w, r) || w.providerPaymentId() == null || r.paymentId() == null || r.ledgerTransactionId() == null
                || w.reservedPaise() != w.amountPaise()) {
            return Match.OTHER;
        }
        if (r.amountMinor() != w.amountPaise() || !PaymentCreator.CURRENCY.equals(r.currency())) {
            return Match.WRONG_AMOUNT;
        }
        return Match.MATCHED;
    }
}
