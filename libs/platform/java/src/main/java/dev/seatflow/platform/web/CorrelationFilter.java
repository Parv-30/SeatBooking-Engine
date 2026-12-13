package dev.seatflow.platform.web;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.security.authentication.AuthenticationServiceException;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.HandlerMapping;

/**
 * Correlation and trace ids with the rules of libs/platform/httpx, and exactly one log line per
 * request (route pattern only: never raw paths, headers or bodies). Runs before security so that
 * refused requests are logged and carry the id too.
 */
public class CorrelationFilter extends OncePerRequestFilter {

    public static final String HEADER = "X-Correlation-Id";
    public static final String CORRELATION_ID = "correlationId";
    public static final String TRACE_ID = "traceId";

    private static final Logger LOG = LoggerFactory.getLogger(CorrelationFilter.class);
    private static final Pattern SAFE_ID = Pattern.compile("[A-Za-z0-9._-]{1,128}");

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        long start = System.nanoTime();
        String correlationId = request.getHeader(HEADER);
        if (correlationId == null || !SAFE_ID.matcher(correlationId).matches()) {
            correlationId = Ids.correlationId();
        }
        // The agent's span first: its trace is the one the backend stores, whatever the header said.
        String traceId = Traces.currentTraceId();
        if (traceId == null) {
            traceId = Ids.fromTraceparent(request.getHeader("traceparent"));
        }
        MDC.put(CORRELATION_ID, correlationId);
        MDC.put(TRACE_ID, traceId == null ? Ids.traceId() : traceId);
        response.setHeader(HEADER, correlationId);
        int status = HttpServletResponse.SC_INTERNAL_SERVER_ERROR;
        try {
            chain.doFilter(request, response);
            status = response.getStatus();
        } catch (AuthenticationServiceException e) {
            // The signing keys cannot be fetched: not the caller's fault, and retryable.
            Failures.log(LOG, e);
            status = HttpServletResponse.SC_SERVICE_UNAVAILABLE;
            write(response, status, "AUTH_UNAVAILABLE", "signing keys unavailable");
        } catch (IOException | ServletException | RuntimeException e) {
            Failures.log(LOG, e);
            write(response, status, "INTERNAL", "internal error");
        } finally {
            Object route = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
            LOG.atInfo()
                    .addKeyValue("method", request.getMethod())
                    .addKeyValue("route", route == null ? "unmatched" : route.toString())
                    .addKeyValue("status", status)
                    .addKeyValue("durationMs", (System.nanoTime() - start) / 1_000_000.0)
                    .log("request");
            MDC.remove(CORRELATION_ID);
            MDC.remove(TRACE_ID);
        }
    }

    private static void write(HttpServletResponse response, int status, String code, String message)
            throws IOException {
        if (!response.isCommitted()) {
            // Drops partial output (and a writer already taken) of the failed handler.
            String correlationId = response.getHeader(HEADER);
            response.reset();
            response.setHeader(HEADER, correlationId);
            ErrorBody.write(response, status, code, message);
        }
    }
}
