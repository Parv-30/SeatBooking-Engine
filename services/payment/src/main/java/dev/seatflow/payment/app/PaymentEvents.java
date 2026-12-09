package dev.seatflow.payment.app;

import dev.seatflow.events.Actor;
import dev.seatflow.platform.outbox.EventDraft;
import dev.seatflow.payment.store.PaymentRow;
import java.util.UUID;

/** Drafts of the payment.events this service publishes for create and booking closure. Payloads never carry card data. */
final class PaymentEvents {

    static final String TOPIC = "payment.events";
    private static final Actor SYSTEM = new Actor("payment-service", "system");

    private PaymentEvents() {
    }

    static EventDraft initiated(PaymentRow row, String currency) {
        return new EventDraft("PaymentInitiated", row.paymentId().toString(), SYSTEM, null,
                "{\"paymentId\":\"" + row.paymentId() + "\",\"bookingId\":\"" + row.bookingId()
                        + "\",\"amountPaise\":" + row.amountPaise() + ",\"currency\":\"" + currency + "\"}");
    }

    static EventDraft failed(UUID paymentId, UUID bookingId, String failureCode, String causationId) {
        return new EventDraft("PaymentFailed", paymentId.toString(), SYSTEM, causationId,
                "{\"paymentId\":\"" + paymentId + "\",\"bookingId\":\"" + bookingId + "\",\"failureCode\":\""
                        + failureCode + "\"}");
    }
}
