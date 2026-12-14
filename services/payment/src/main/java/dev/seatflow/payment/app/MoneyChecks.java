package dev.seatflow.payment.app;

import dev.seatflow.payment.app.BookingMoney.Check;
import dev.seatflow.payment.app.BookingMoney.Entries;
import dev.seatflow.payment.app.BookingMoney.Side;
import dev.seatflow.payment.provider.ProviderModels.PaymentReport;
import dev.seatflow.payment.provider.ProviderModels.Posting;
import dev.seatflow.payment.provider.ProviderModels.ProviderRefund;
import dev.seatflow.payment.store.PaymentStore;
import dev.seatflow.payment.store.RefundStore;
import java.util.ArrayList;
import java.util.List;

/**
 * Whether SeatFlow's records of one booking agree with the provider's. {@code MATCH} and {@code MISMATCH} are said
 * only about what both sides showed; {@code PENDING} is work still in progress, {@code UNKNOWN} a side that was not
 * read. Amounts are paise; a missing record counts as zero only when the side answered that it has none.
 */
final class MoneyChecks {

    private static final String CURRENCY = "INR";

    private MoneyChecks() {
    }

    static List<Check> of(PaymentStore.Money payment, RefundStore.Money refund, Side<PaymentReport> theirPayment,
                          Side<ProviderRefund> theirRefund, Entries entries) {
        List<Check> checks = new ArrayList<>();
        Long charged = payment == null ? null : payment.postedPaise() != null ? payment.postedPaise()
                : (Long) payment.amountPaise();
        Long refunded = refund == null ? null : (Long) refund.amountPaise();

        PaymentReport p = theirPayment.record();
        if (payment != null || !theirPayment.missing()) {
            checks.add(new Check("CHARGE", chargeResult(payment, charged, theirPayment), charged,
                    p == null ? null : p.amountMinor()));
        }
        ProviderRefund r = theirRefund.record();
        if (refund != null || r != null) {
            checks.add(new Check("REFUND", refundResult(refund, theirRefund), refunded,
                    r == null ? null : r.amountMinor()));
        }

        boolean complete = "COMPLETE".equals(entries.state());
        Long chargeSum = complete ? sum(entries, "CHARGE") : null;
        if (payment != null || (complete && chargeSum != 0)) {
            String result;
            if (!complete) {
                result = "UNKNOWN";
            } else if (payment != null && "SETTLED".equals(payment.status())) {
                boolean itsEntry = entries.items().stream()
                        .anyMatch(e -> e.ledgerTransactionId().equals(payment.ledgerTransactionId()));
                result = itsEntry && chargeSum.equals(charged) ? "MATCH" : "MISMATCH";
            } else if (payment == null || "FAILED".equals(payment.status())) {
                result = chargeSum == 0 ? "MATCH" : "MISMATCH";
            } else {
                result = chargeSum == 0 || chargeSum.equals(charged) ? "PENDING" : "MISMATCH";
            }
            checks.add(new Check("CHARGE_ENTRY", result,
                    payment != null && "SETTLED".equals(payment.status()) ? charged : (Long) 0L, chargeSum));
        }
        Long refundSum = complete ? sum(entries, "REFUND") : null;
        if (refund != null || (complete && refundSum != 0)) {
            boolean settled = refund != null && "SETTLED".equals(refund.status());
            String result;
            if (!complete) {
                result = "UNKNOWN";
            } else if (settled) {
                result = refundSum.equals(refunded) ? "MATCH" : "MISMATCH";
            } else if (refund != null) {
                result = refundSum == 0 || refundSum.equals(refunded) ? "PENDING" : "MISMATCH";
            } else {
                result = "MISMATCH";
            }
            checks.add(new Check("REFUND_ENTRY", result, settled ? refunded : (Long) 0L, refundSum));
        }
        return checks;
    }

    private static String chargeResult(PaymentStore.Money ours, Long charged, Side<PaymentReport> theirs) {
        if (theirs.unread()) {
            return "UNKNOWN";
        }
        PaymentReport p = theirs.record();
        String word = p == null ? null : p.status();
        if (ours == null) {
            return "failed".equals(word) ? "MATCH" : "MISMATCH";
        }
        if ("FAILED".equals(ours.status())) {
            return word == null || "failed".equals(word) ? "MATCH"
                    : "processing".equals(word) ? "PENDING" : "MISMATCH";
        }
        if (p != null && (p.amountMinor() != charged || !CURRENCY.equals(p.currency()))) {
            return "MISMATCH";
        }
        if ("SETTLED".equals(ours.status())) {
            return "succeeded".equals(word) ? "MATCH" : "MISMATCH";
        }
        return "PENDING";
    }

    private static String refundResult(RefundStore.Money ours, Side<ProviderRefund> theirs) {
        if (theirs.unread()) {
            return "UNKNOWN";
        }
        ProviderRefund r = theirs.record();
        if (ours == null) {
            return "MISMATCH";
        }
        if (r != null && (r.amountMinor() != ours.amountPaise() || !CURRENCY.equals(r.currency()))) {
            return "MISMATCH";
        }
        if ("SETTLED".equals(ours.status())) {
            return r != null && "succeeded".equals(r.status()) ? "MATCH" : "MISMATCH";
        }
        return "PENDING";
    }

    private static Long sum(Entries entries, String type) {
        return entries.items().stream().filter(e -> type.equals(e.type())).mapToLong(Posting::amountMinor).sum();
    }
}
