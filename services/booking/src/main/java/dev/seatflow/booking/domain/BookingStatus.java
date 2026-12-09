package dev.seatflow.booking.domain;

/** Booking states of RFC 0002 section 5.1. There is deliberately no generic FAILED. Declaration order is the column order of the grid. */
public enum BookingStatus {
    PENDING, RESERVING_SEATS, AWAITING_PAYMENT, PAYMENT_UNKNOWN, CONFIRMING_SEATS, CONFIRMED,
    FAILED_SEATS_UNAVAILABLE, FAILED_PAYMENT, COMPENSATING, REFUND_PENDING, REFUNDED,
    CANCELLATION_PENDING, CANCELLED, EXPIRED
}
