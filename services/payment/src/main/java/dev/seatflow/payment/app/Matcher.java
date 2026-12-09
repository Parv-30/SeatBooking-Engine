package dev.seatflow.payment.app;

import dev.seatflow.payment.provider.ProviderModels.ProviderPayment;
import dev.seatflow.payment.store.PaymentWork;

/**
 * The match of RFC 0002 5.2: whether a posted provider record is the one this payment is waiting for. Reference,
 * provider payment id and ledger transaction id decide whether it is about this payment at all; only then are
 * amount and currency compared. Pure, so every caller (webhook, status query, verifier) judges the same way.
 */
public final class Matcher {

    /** MATCHED: settle. WRONG_AMOUNT: money moved but not the expected amount (D15). OTHER: not this payment's record. */
    public enum Match { MATCHED, WRONG_AMOUNT, OTHER }

    private Matcher() {
    }

    /** Only meaningful for a provider record with {@code status == succeeded}. */
    public static Match match(PaymentWork w, ProviderPayment r) {
        if (!ours(w, r) || r.paymentId() == null || r.ledgerTransactionId() == null) {
            return Match.OTHER;
        }
        if (w.row().ledgerTxnId() != null && !w.row().ledgerTxnId().equals(r.ledgerTransactionId())) {
            return Match.OTHER;
        }
        if (r.amountMinor() != w.row().amountPaise() || !PaymentCreator.CURRENCY.equals(r.currency())) {
            return Match.WRONG_AMOUNT;
        }
        return Match.MATCHED;
    }

    /** The provider object is about this booking and, once known, this provider payment. */
    public static boolean ours(PaymentWork w, ProviderPayment p) {
        return w.bookingId().toString().equals(p.reference())
                && (w.providerPaymentId() == null || p.paymentId() == null || w.providerPaymentId().equals(p.paymentId()));
    }
}
