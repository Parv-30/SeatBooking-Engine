package dev.seatflow.booking.payment;

import java.util.UUID;

/** What a create-payment call ended in (RFC 0002 6.4). */
public sealed interface CreateAnswer {

    /** Payment has the payment record (new, or the stored one replayed). */
    record Accepted(UUID paymentId) implements CreateAnswer {
    }

    /** Definitive: no payment exists for this booking and none will ({@code 409 BOOKING_CLOSED|PAY_BY_EXPIRED}). */
    record NoPayment(String code) implements CreateAnswer {
    }

    /** Anything else: the same create is sent again later. Uncertainty never compensates. */
    record Retry(String code) implements CreateAnswer {
    }
}
