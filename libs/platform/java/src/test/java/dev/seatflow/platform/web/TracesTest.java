package dev.seatflow.platform.web;

import static org.assertj.core.api.Assertions.assertThat;

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceState;
import io.opentelemetry.context.Scope;
import org.junit.jupiter.api.Test;

class TracesTest {

    private static final String TRACE = "4bf92f3577b34da6a3ce929d0e0e4736";
    private static final String SPAN = "00f067aa0ba902b7";

    private static Scope span(String traceId) {
        return Span.wrap(SpanContext.create(traceId, SPAN, TraceFlags.getSampled(), TraceState.getDefault()))
                .makeCurrent();
    }

    @Test
    void thereIsNothingToPropagateWithoutASpan() {
        assertThat(Traces.currentTraceId()).isNull();
        assertThat(Traces.traceparent(TRACE)).isNull();
    }

    @Test
    void theTraceparentIsGivenOnlyForTheCurrentTrace() {
        try (Scope ignored = span(TRACE)) {
            assertThat(Traces.currentTraceId()).isEqualTo(TRACE);
            assertThat(Traces.traceparent(TRACE)).isEqualTo("00-" + TRACE + "-" + SPAN + "-01");
            assertThat(Traces.traceparent("a".repeat(32))).isNull();
        }
    }

    /** A sweep runs under its own span but works for a booking whose trace id is stored. */
    @Test
    void joiningSwitchesToTheStoredTraceAndBack() {
        String stored = "a".repeat(32);
        try (Scope ignored = span(TRACE)) {
            try (Scope joined = Traces.join(stored)) {
                assertThat(Traces.currentTraceId()).isEqualTo(stored);
            }
            assertThat(Traces.currentTraceId()).isEqualTo(TRACE);
        }
    }

    @Test
    void joiningKeepsTheSpanOfTheSameTraceAndIgnoresUnusableIds() {
        try (Scope ignored = span(TRACE)) {
            for (String id : new String[] {TRACE, null, "not-a-trace-id", "0".repeat(32)}) {
                try (Scope joined = Traces.join(id)) {
                    assertThat(Traces.traceparent(TRACE)).contains(SPAN);
                }
            }
        }
    }
}
