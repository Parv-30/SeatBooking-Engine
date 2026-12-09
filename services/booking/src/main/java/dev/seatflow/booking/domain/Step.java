package dev.seatflow.booking.domain;

/** The idempotent remote steps a lease holder runs after a transition commits (RFC 0002 section 5, rules). */
public enum Step {
    RESERVE_SEATS, START_PAYMENT, CONFIRM_SEATS, RELEASE_SEATS
}
