package dev.seatflow.booking.payment;

import java.time.Instant;
import java.util.UUID;

/** What Booking asks Payment to charge. The card token is opaque and never part of {@link #toString}. */
public record PaymentCommand(UUID bookingId, String userId, long amountPaise, String currency, String cardToken,
        Instant payBy) {

    @Override
    public String toString() {
        return "PaymentCommand[bookingId=" + bookingId + "]";
    }
}
