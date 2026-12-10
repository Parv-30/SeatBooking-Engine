package dev.seatflow.booking.app;

import java.util.UUID;

/**
 * What the source of a trigger knows about it (all optional; each effect reads what it needs).
 *
 * @param amountPaise the settled or posted amount of a settlement
 * @param currency its currency
 * @param refundForced the money settled for a payment that is refunded anyway (RFC 0002 P9)
 * @param refundedPaise the amount of a settled refund
 * @param paymentId Payment's id of the payment
 * @param refundStatus the display mirror a refund event stands for
 * @param reason a code for {@code status_reason} and the event payload (a failure code)
 * @param causationId the id of the consumed event that raised the trigger, for the events it causes
 */
public record TriggerData(Long amountPaise, String currency, boolean refundForced, Long refundedPaise, UUID paymentId,
        String refundStatus, String reason, String causationId) {

    public static final TriggerData NONE = new TriggerData(null, null, false, null, null, null, null, null);

    /** The same trigger, caused by the consumed event {@code eventId}. */
    public TriggerData causedBy(UUID eventId) {
        return new TriggerData(amountPaise, currency, refundForced, refundedPaise, paymentId, refundStatus, reason,
                eventId.toString());
    }

    public static TriggerData settlement(UUID paymentId, long amountPaise, String currency, boolean refundForced) {
        return new TriggerData(amountPaise, currency, refundForced, null, paymentId, null, null, null);
    }

    public static TriggerData failure(UUID paymentId, String failureCode) {
        return new TriggerData(null, null, false, null, paymentId, null, failureCode, null);
    }

    public static TriggerData payment(UUID paymentId) {
        return new TriggerData(null, null, false, null, paymentId, null, null, null);
    }

    public static TriggerData refund(UUID paymentId, String refundStatus, Long refundedPaise) {
        return new TriggerData(null, null, false, refundedPaise, paymentId, refundStatus, null, null);
    }
}
