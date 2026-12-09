package dev.seatflow.payment.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.seatflow.events.Actor;
import dev.seatflow.platform.outbox.EventDraft;
import dev.seatflow.payment.store.PaymentRow;
import java.util.UUID;

/** Drafts of the payment.events this service publishes for create and booking closure. Payloads never carry card data. */
final class PaymentEvents {

    static final String TOPIC = "payment.events";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Actor SYSTEM = new Actor("payment-service", "system");

    private PaymentEvents() {
    }

    static EventDraft initiated(PaymentRow row, String currency) {
        var payload = JSON.createObjectNode().put("paymentId", row.paymentId().toString())
                .put("bookingId", row.bookingId().toString()).put("amountPaise", row.amountPaise())
                .put("currency", currency);
        return new EventDraft("PaymentInitiated", row.paymentId().toString(), SYSTEM, null, payload.toString());
    }

    static EventDraft failed(UUID paymentId, UUID bookingId, String failureCode, String causationId) {
        var payload = JSON.createObjectNode().put("paymentId", paymentId.toString())
                .put("bookingId", bookingId.toString()).put("failureCode", failureCode);
        return new EventDraft("PaymentFailed", paymentId.toString(), SYSTEM, causationId, payload.toString());
    }
}
