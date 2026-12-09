package dev.seatflow.booking.domain;

/** The saga kinds of RFC 0002 section 4.1 (saga_state.saga). */
public enum Saga {
    CHECKOUT, CANCEL, COMPENSATE
}
