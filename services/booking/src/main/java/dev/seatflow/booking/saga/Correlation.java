package dev.seatflow.booking.saga;

import dev.seatflow.platform.web.CorrelationFilter;
import java.util.function.Supplier;
import org.slf4j.MDC;

/**
 * Gives work that has no request or event (a sweep) the booking's stored correlation and trace ids, so its events and
 * logs join the booking's own trail instead of getting random ids. Ids already in the context are kept.
 */
public final class Correlation {

    private Correlation() {
    }

    public static <T> T with(String correlationId, String traceId, Supplier<T> work) {
        boolean correlation = putIfAbsent(CorrelationFilter.CORRELATION_ID, correlationId);
        boolean trace = putIfAbsent(CorrelationFilter.TRACE_ID, traceId);
        try {
            return work.get();
        } finally {
            if (correlation) {
                MDC.remove(CorrelationFilter.CORRELATION_ID);
            }
            if (trace) {
                MDC.remove(CorrelationFilter.TRACE_ID);
            }
        }
    }

    private static boolean putIfAbsent(String key, String value) {
        if (value == null || value.isBlank() || MDC.get(key) != null) {
            return false;
        }
        MDC.put(key, value);
        return true;
    }
}
