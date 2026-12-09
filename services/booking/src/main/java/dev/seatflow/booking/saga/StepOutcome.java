package dev.seatflow.booking.saga;

/** What a saga step run ended in. The runner applies it to {@code saga_state} through the owner-checked store. */
public sealed interface StepOutcome {

    /** The step is finished (or was already). */
    record Done() implements StepOutcome {
    }

    /** Transient: run it again after the back-off; {@code code} is kept as the last error. */
    record Retry(String code) implements StepOutcome {
    }

    /** Needs a person: stop retrying, alert; the booking is not changed. */
    record Stuck(String code) implements StepOutcome {
    }
}
