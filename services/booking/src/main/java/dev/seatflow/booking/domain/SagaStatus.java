package dev.seatflow.booking.domain;

/** saga_state.status: a step is ACTIVE until it is DONE, or STUCK once it needs a person (alerted). */
public enum SagaStatus {
    ACTIVE, DONE, STUCK
}
