package dev.seatflow.payment.app;

import java.time.Instant;
import java.util.UUID;

/** A validated create request. The card token is opaque and is never logged or put in an event. */
public record CreatePayment(UUID bookingId, String userId, long amountPaise, String currency, String cardToken,
                            Instant payBy) {

    @Override
    public String toString() {
        return "CreatePayment[bookingId=" + bookingId + "]";
    }
}
