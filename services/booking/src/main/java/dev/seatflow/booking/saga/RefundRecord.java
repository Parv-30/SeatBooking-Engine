package dev.seatflow.booking.saga;

import dev.seatflow.booking.app.BookingTransitions;
import dev.seatflow.booking.app.TriggerData;
import dev.seatflow.booking.domain.Trigger;
import dev.seatflow.booking.payment.PaymentState;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * Applies the refund in Payment's record as the triggers its events would have raised; the grid decides what each means
 * in the booking's state. Used by the sweeps, inside their transaction with the booking locked.
 */
@Component
public class RefundRecord {

    private final BookingTransitions transitions;
    private final SagaAlerts alerts;

    public RefundRecord(BookingTransitions transitions, SagaAlerts alerts) {
        this.transitions = transitions;
        this.alerts = alerts;
    }

    /** @param p a record that has a refund */
    public void apply(UUID bookingId, PaymentState p) {
        String status = p.refund().status();
        switch (status) {
            case "SETTLED" -> transitions.apply(bookingId, Trigger.REFUND_SETTLED,
                    TriggerData.refund(p.paymentId(), status, p.refund().amountPaise()));
            // also a refund rejected at creation: a compensating or cancelled booking stays as it is until a person
            // resolves it (RFC 5.1)
            case "FAILED_ESCALATED" -> transitions.apply(bookingId, Trigger.REFUND_OTHER,
                    TriggerData.refund(p.paymentId(), status, null));
            case "REQUESTED", "PENDING", "UNKNOWN" -> {
                transitions.apply(bookingId, Trigger.REFUND_CREATED,
                        TriggerData.refund(p.paymentId(), "REQUESTED", null));
                if (!"REQUESTED".equals(status)) {
                    transitions.apply(bookingId, Trigger.REFUND_OTHER, TriggerData.refund(p.paymentId(), status, null));
                }
            }
            default -> alerts.raise("refund_status_unknown", bookingId, "payment reports an unknown refund status");
        }
    }
}
