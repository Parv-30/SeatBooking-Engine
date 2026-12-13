package dev.seatflow.platform.web;

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.SpanId;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceId;
import io.opentelemetry.api.trace.TraceState;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import java.util.concurrent.ThreadLocalRandom;

/**
 * The trace ids of the current OpenTelemetry span. Only the API is on the classpath: there is a current span only when
 * the Java agent runs (compose: {@code OTEL_JAVA_ENABLED}), so without it every method here does nothing visible.
 */
public final class Traces {

    private Traces() {}

    /** Null without a valid span. */
    public static String currentTraceId() {
        SpanContext span = Span.current().getSpanContext();
        return span.isValid() ? span.getTraceId() : null;
    }

    /** The traceparent of the current span, or null unless that span belongs to {@code traceId}. */
    public static String traceparent(String traceId) {
        SpanContext span = Span.current().getSpanContext();
        if (!span.isValid() || !span.getTraceId().equals(traceId)) {
            return null;
        }
        return "00-" + traceId + "-" + span.getSpanId() + "-" + span.getTraceFlags().asHex();
    }

    /**
     * The traceparent header an HTTP client sets itself for {@code traceId}: null when there is a current span (the
     * agent writes the header then) or the id is not a trace id.
     */
    public static String headerWithoutSpan(String traceId) {
        if (currentTraceId() != null || !usable(traceId)) {
            return null;
        }
        return "00-" + traceId + "-" + newSpanId() + "-01";
    }

    /**
     * Makes {@code traceId} the current trace while another one (a sweep's, a worker's) or none is current, so that the
     * agent carries the stored id to the next service: it replaces any traceparent header the caller set. Close it
     * right after the send.
     */
    public static Scope join(String traceId) {
        if (!usable(traceId) || traceId.equals(currentTraceId())) {
            return Scope.noop();
        }
        SpanContext parent = SpanContext.createFromRemoteParent(
                traceId, newSpanId(), TraceFlags.getSampled(), TraceState.getDefault());
        return Context.current().with(Span.wrap(parent)).makeCurrent();
    }

    private static boolean usable(String traceId) {
        return traceId != null && TraceId.isValid(traceId);
    }

    private static String newSpanId() {
        return SpanId.fromLong(ThreadLocalRandom.current().nextLong() | 1L);
    }
}
