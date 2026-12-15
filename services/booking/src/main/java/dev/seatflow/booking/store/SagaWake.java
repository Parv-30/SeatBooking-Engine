package dev.seatflow.booking.store;

import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Lets the transaction that makes a step due ask for a sweep pass at once instead of waiting for the next 5 s tick. Only a
 * hint: the step is already durable in {@code saga_state}, so a wake that is lost, coalesced or never delivered (sweep off,
 * process dead) costs latency, never correctness. It has no dependencies so the store can call it without a cycle.
 */
@Component
public class SagaWake {

    private volatile Runnable listener = () -> {
    };

    /** The sweep registers itself here. */
    public void listen(Runnable wake) {
        this.listener = wake;
    }

    /** Wakes the sweep once the current transaction has committed (at once when there is none). Never throws. */
    public void afterCommit() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    poke();
                }
            });
        } else {
            poke();
        }
    }

    private void poke() {
        try {
            listener.run();
        } catch (RuntimeException ignored) {
            // a hint only: the sweep finds the step by its timer
        }
    }
}
