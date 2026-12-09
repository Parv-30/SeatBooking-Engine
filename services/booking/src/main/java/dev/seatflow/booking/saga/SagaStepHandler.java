package dev.seatflow.booking.saga;

import dev.seatflow.booking.domain.Step;
import java.util.UUID;

/**
 * One remote step of a saga (RFC 0002 section 5, rules): idempotent, run after the transition that scheduled it
 * committed, by a lease holder. It may commit its own follow-up transition and schedule the next step in one
 * transaction ({@link SagaRunner#currentOwner()} names the lease holder for the owner-checked store calls); whatever
 * it returns is applied by the runner, and is a no-op if the step was already finished or taken over.
 */
public interface SagaStepHandler {

    Step step();

    StepOutcome run(UUID bookingId);
}
