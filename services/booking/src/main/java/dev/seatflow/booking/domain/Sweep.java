package dev.seatflow.booking.domain;

/** The sweeps that look for bookings by their own state and deadlines (RFC 0002 section 6.7). */
public enum Sweep {
    FLAG_LEAD, UNKNOWN_DEADLINE, UNPAID_EXPIRY, RESERVE_DEADLINE, MISSING_EVENT, REFUND_OBLIGATION,
    SHOW_CANCELLED
}
