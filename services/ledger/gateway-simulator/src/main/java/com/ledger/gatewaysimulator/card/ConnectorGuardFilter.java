package com.ledger.gatewaysimulator.card;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.FilterChain;
import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * Runs before anything else can read a request:
 * <ul>
 *   <li>on the public connector everything but tokenization, written exactly as its path, is 404,
 *       including the error dispatch of a request the container refused itself;</li>
 *   <li>on the internal connector the card routes need the service key;</li>
 *   <li>tokenization takes a JSON body and no query string. Anything else is refused here, before the
 *       servlet container or the framework parses card data into parameters or writes it to a
 *       multipart temp file.</li>
 * </ul>
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
@ConditionalOnProperty(name = "sim.card.enabled", havingValue = "true", matchIfMissing = true)
class ConnectorGuardFilter extends OncePerRequestFilter {

    private static final String SERVICE_KEY_HEADER = "X-Sim-Service-Key";

    private final ConnectorConfig connectors;
    private final byte[] serviceKey;

    // No fallback: without SIM_SERVICE_KEY the application does not start.
    ConnectorGuardFilter(ConnectorConfig connectors, @Value("${sim.service-key}") String serviceKey) {
        if (serviceKey.isBlank()) {
            throw new IllegalStateException("sim.service-key is empty");
        }
        this.connectors = connectors;
        this.serviceKey = bytes(serviceKey);
    }

    /** The container refuses some requests itself (TRACE), and only the error dispatch reaches a filter. */
    @Override
    protected boolean shouldNotFilterErrorDispatch() {
        return false;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
            throws IOException, ServletException {
        boolean publicPort = connectors.isPublic(req.getLocalPort());
        if (req.getDispatcherType() == DispatcherType.ERROR) {
            // A failed tokenization keeps its error body; nothing else gets the error page in public.
            if (publicPort && !isTokenization((String) req.getAttribute(RequestDispatcher.ERROR_METHOD),
                    (String) req.getAttribute(RequestDispatcher.ERROR_REQUEST_URI))) {
                res.setStatus(HttpServletResponse.SC_NOT_FOUND);
                return;
            }
            chain.doFilter(req, res);
            return;
        }
        // The router matches the raw URI, the container the decoded and normalised path. Opening a
        // route takes the exact raw form; protecting one takes either form.
        String raw = req.getRequestURI();
        String normalised = req.getServletPath();
        if (publicPort) {
            if (!isTokenization(req.getMethod(), raw)) {
                res.setStatus(HttpServletResponse.SC_NOT_FOUND);
                return;
            }
        } else if ((raw.startsWith("/v1/") || normalised.startsWith("/v1/"))
                && !MessageDigest.isEqual(serviceKey, bytes(req.getHeader(SERVICE_KEY_HEADER)))) {
            res.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            return;
        }
        if ("POST".equals(req.getMethod())
                && (TokenController.PATH.equals(raw) || TokenController.PATH.equals(normalised))
                && (req.getQueryString() != null || !isJson(req.getContentType()))) {
            res.setStatus(422);
            res.setContentType(MediaType.APPLICATION_JSON_VALUE);
            res.getWriter().write("{\"code\":\"" + TokenController.INVALID_CARD.code()
                    + "\",\"message\":\"" + TokenController.INVALID_CARD.message() + "\"}");
            return;
        }
        chain.doFilter(req, res);
    }

    private static boolean isTokenization(String method, String rawUri) {
        return TokenController.PATH.equals(rawUri) && ("POST".equals(method) || "OPTIONS".equals(method));
    }

    private static boolean isJson(String contentType) {
        if (contentType == null) {
            return false;
        }
        int parameters = contentType.indexOf(';');
        String type = parameters < 0 ? contentType : contentType.substring(0, parameters);
        return MediaType.APPLICATION_JSON_VALUE.equalsIgnoreCase(type.trim());
    }

    private static byte[] bytes(String value) {
        return value == null ? new byte[0] : value.getBytes(StandardCharsets.UTF_8);
    }
}
