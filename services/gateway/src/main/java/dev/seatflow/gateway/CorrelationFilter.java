package dev.seatflow.gateway;

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatusCode;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

/**
 * Correlation and trace ids by the rules of libs/platform (keep a safe incoming X-Correlation-Id, else make one) and
 * one log line per request with the route id only: never paths, headers or bodies.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
class CorrelationFilter implements WebFilter {

    static final String HEADER = "X-Correlation-Id";
    private static final Pattern SAFE_ID = Pattern.compile("[A-Za-z0-9._-]{1,128}");
    private static final Pattern TRACEPARENT =
            Pattern.compile("00-(?!0{32})([0-9a-f]{32})-(?!0{16})[0-9a-f]{16}-[0-9a-f]{2}");
    private static final Logger LOG = LoggerFactory.getLogger(CorrelationFilter.class);

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        String given = exchange.getRequest().getHeaders().getFirst(HEADER);
        String id = given != null && SAFE_ID.matcher(given).matches() ? given : UUID.randomUUID().toString();
        ServerWebExchange tagged = exchange.mutate().request(r -> r.headers(h -> h.set(HEADER, id))).build();
        tagged.getResponse().beforeCommit(() -> {
            tagged.getResponse().getHeaders().set(HEADER, id); // replaces the service's echo, never doubles it
            return Mono.empty();
        });
        // read here: the agent's span is current while the request is being assembled, not when it completes
        String traceId = traceId(tagged.getRequest().getHeaders().getFirst("traceparent"));
        long start = System.nanoTime();
        return chain.filter(tagged).doFinally(signal -> {
            Route route = tagged.getAttribute(ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR);
            HttpStatusCode status = tagged.getResponse().getStatusCode();
            LOG.atInfo().addKeyValue("correlationId", id).addKeyValue("traceId", traceId)
                    .addKeyValue("method", tagged.getRequest().getMethod().name())
                    .addKeyValue("route", route == null ? "unmatched" : route.getId())
                    .addKeyValue("status", status == null ? 200 : status.value())
                    .addKeyValue("durationMs", (System.nanoTime() - start) / 1_000_000.0)
                    .log("request");
        });
    }

    /** The agent's span, else the caller's traceparent, else a new id. */
    private static String traceId(String traceparent) {
        SpanContext span = Span.current().getSpanContext();
        if (span.isValid()) {
            return span.getTraceId();
        }
        var match = traceparent == null ? null : TRACEPARENT.matcher(traceparent);
        return match != null && match.matches() ? match.group(1) : UUID.randomUUID().toString().replace("-", "");
    }
}
