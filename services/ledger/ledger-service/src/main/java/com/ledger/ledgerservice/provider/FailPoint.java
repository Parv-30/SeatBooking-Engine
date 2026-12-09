package com.ledger.ledgerservice.provider;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Set;
import java.util.UUID;
import java.util.function.IntConsumer;

/**
 * The process-kill points of the provider failure tests ({@code services/ledger/failure}). With
 * {@code ledger.failpoints.enabled=true} and {@code ledger.failpoint=<name>} the JVM is halted (exit
 * code 137, as a kill -9, with no shutdown hook and no transaction rollback of its own) the moment
 * the named point is reached.
 * <p>
 * Without {@code ledger.failpoints.enabled=true} nothing can halt the process, and a start with a
 * {@code ledger.failpoint} set fails: a leftover setting must never go unnoticed in a deployment.
 * The deployment's Compose file never sets either.
 */
@Component
class FailPoint implements CrashHooks {

    /** The points the card step passes: the answer of the gateway has arrived, nothing is recorded yet. */
    static final Set<String> POINTS = Set.of("after-capture", "after-card-refund", "after-void-call");

    private static final Logger log = LoggerFactory.getLogger(FailPoint.class);

    private final String armed;
    private final IntConsumer halt;

    @Autowired
    FailPoint(@Value("${ledger.failpoints.enabled:false}") boolean enabled,
              @Value("${ledger.failpoint:}") String point) {
        this(enabled, point, status -> Runtime.getRuntime().halt(status));
    }

    FailPoint(boolean enabled, String point, IntConsumer halt) {
        String name = point == null ? "" : point.trim();
        if (!name.isEmpty() && !enabled) {
            throw new IllegalStateException("ledger.failpoint is set but ledger.failpoints.enabled is not true");
        }
        if (!name.isEmpty() && !POINTS.contains(name)) {
            throw new IllegalStateException("ledger.failpoint is not a known point (known: " + POINTS + ")");
        }
        this.armed = enabled && !name.isEmpty() ? name : null;
        this.halt = halt;
        if (enabled) {
            log.warn("FAILPOINTS ENABLED: the process will halt at '{}'. For failure tests only.",
                    armed == null ? "(none)" : armed);
        }
    }

    /** Halts the process with exit code 137 if {@code name} is the armed point. */
    void hit(String name) {
        if (armed != null && armed.equals(name)) {
            log.error("alert=FAILPOINT_HALT halting at {}", name);
            halt.accept(137);
        }
    }

    @Override
    public void at(String point, UUID objectId) {
        hit(point);
    }
}
