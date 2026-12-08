package com.ledger.ledgerservice.merchant;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Set;

/**
 * With {@code ledger.api.legacy.enabled=false} (SeatFlow) the upstream routes answer 404, so their
 * "no Authorization header means internal" rule and the spoofable {@code X-Internal-Caller} header
 * are unreachable. A new route outside {@code /v1} must be added here (LegacyApiGateIT checks it).
 */
@Component
public class LegacyApiGate extends OncePerRequestFilter {

    private static final Set<String> LEGACY_ROOTS =
            Set.of("transactions", "accounts", "wallets", "transfers", "reconciliation");

    private final boolean legacyEnabled;

    public LegacyApiGate(@Value("${ledger.api.legacy.enabled:true}") boolean legacyEnabled) {
        this.legacyEnabled = legacyEnabled;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return legacyEnabled;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        // Servlet path, not the request URI: the container has decoded and normalized it.
        String path = request.getServletPath() + (request.getPathInfo() == null ? "" : request.getPathInfo());
        String[] segments = path.split("/", 3);
        if (segments.length > 1 && LEGACY_ROOTS.contains(segments[1])) {
            response.sendError(HttpServletResponse.SC_NOT_FOUND);
            return;
        }
        chain.doFilter(request, response);
    }
}
