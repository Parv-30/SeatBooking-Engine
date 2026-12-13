package dev.seatflow.platform.web;

import static org.assertj.core.api.Assertions.assertThat;

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceState;
import io.opentelemetry.context.Scope;
import jakarta.servlet.FilterChain;
import java.util.ArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.MDC;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/** Same rules as libs/platform/httpx. */
class CorrelationFilterTest {

    private record Seen(String correlationId, String traceId, String echoed) {}

    private static Seen run(String header, String value) throws Exception {
        var request = new MockHttpServletRequest("GET", "/v1/things/1");
        if (value != null) {
            request.addHeader(header, value);
        }
        var response = new MockHttpServletResponse();
        var seen = new ArrayList<String>();
        FilterChain chain = (req, res) -> {
            seen.add(MDC.get("correlationId"));
            seen.add(MDC.get("traceId"));
        };
        new CorrelationFilter().doFilter(request, response, chain);
        assertThat(MDC.get("correlationId")).isNull();
        assertThat(MDC.get("traceId")).isNull();
        return new Seen(seen.get(0), seen.get(1), response.getHeader("X-Correlation-Id"));
    }

    @Test
    void theTraceIdOfTheCurrentSpanWinsOverTheHeader() throws Exception {
        String traceId = "4bf92f3577b34da6a3ce929d0e0e4736";
        var span = SpanContext.create(traceId, "00f067aa0ba902b7", TraceFlags.getSampled(), TraceState.getDefault());
        try (Scope ignored = Span.wrap(span).makeCurrent()) {
            Seen seen = run("traceparent", "00-" + "a".repeat(32) + "-" + "b".repeat(16) + "-01");
            assertThat(seen.traceId()).isEqualTo(traceId);
        }
    }

    @Test
    void generatesIdsWhenAbsent() throws Exception {
        Seen seen = run("X-Correlation-Id", null);
        assertThat(seen.correlationId()).matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
        assertThat(seen.traceId()).matches("[0-9a-f]{32}");
        assertThat(seen.echoed()).isEqualTo(seen.correlationId());
    }

    @Test
    void preservesASafeCorrelationId() throws Exception {
        String id = "Abc-123_x.y" + "a".repeat(117);
        Seen seen = run("X-Correlation-Id", id);
        assertThat(seen.correlationId()).isEqualTo(id);
        assertThat(seen.echoed()).isEqualTo(id);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "has space", "line\nbreak", "trailing\n", "semi;colon", "é"})
    void replacesAnUnsafeCorrelationId(String value) throws Exception {
        assertThat(run("X-Correlation-Id", value).correlationId()).isNotEqualTo(value).hasSize(36);
    }

    @Test
    void replacesAnOverlongCorrelationId() throws Exception {
        assertThat(run("X-Correlation-Id", "a".repeat(129)).correlationId()).hasSize(36);
    }

    @Test
    void aFailureAfterPartialOutputStillGivesACleanGenericError() throws Exception {
        var request = new MockHttpServletRequest("GET", "/v1/things/1");
        request.addHeader("X-Correlation-Id", "partial-1");
        var response = new MockHttpServletResponse();
        FilterChain chain = (req, res) -> {
            res.getWriter().write("{\"secret\":\"half");
            throw new IllegalStateException("boom");
        };
        new CorrelationFilter().doFilter(request, response, chain);
        assertThat(response.getStatus()).isEqualTo(500);
        assertThat(response.getContentAsString()).isEqualTo("{\"code\":\"INTERNAL\",\"message\":\"internal error\"}");
        assertThat(response.getHeader("X-Correlation-Id")).isEqualTo("partial-1");
    }

    @Test
    void takesTheTraceIdFromTraceparent() throws Exception {
        Seen seen = run("traceparent", "00-4BF92F3577B34DA6A3CE929D0E0E4736-00f067aa0ba902b7-01");
        assertThat(seen.traceId()).isEqualTo("4bf92f3577b34da6a3ce929d0e0e4736");
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "garbage",
        "ff-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01",
        "00-00000000000000000000000000000000-00f067aa0ba902b7-01",
        "00-4bf92f3577b34da6a3ce929d0e0e4736-0000000000000000-01",
        "00-4bf92f3577b34da6a3ce929d0e0e473z-00f067aa0ba902b7-01"
    })
    void ignoresAnInvalidTraceparent(String value) throws Exception {
        assertThat(run("traceparent", value).traceId())
                .matches("[0-9a-f]{32}")
                .doesNotStartWith("4bf92f")
                .isNotEqualTo("0".repeat(32));
    }
}
