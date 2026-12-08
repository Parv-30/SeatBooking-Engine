package com.ledger.ledgerservice.merchant;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.server.PathContainer;
import org.springframework.http.server.RequestPath;

import java.util.Set;

/**
 * Tells whether a request belongs under one of some first path segments, for the filters that guard
 * them. The servlet container and Spring MVC read a path differently: the container resolves dot
 * segments ({@code %2e%2e}, {@code ..;}) before it fills in the servlet path, while Spring routes on
 * the request URI, where such a segment is an ordinary path variable. A request is under a root if
 * either reading says so.
 */
final class RequestRoots {

    private RequestRoots() {
    }

    static boolean isUnder(HttpServletRequest request, Set<String> roots) {
        return roots.contains(servletRoot(request)) || roots.contains(routedRoot(request));
    }

    private static String servletRoot(HttpServletRequest request) {
        String path = request.getServletPath() + (request.getPathInfo() == null ? "" : request.getPathInfo());
        String[] segments = path.split("/", 3);
        return segments.length > 1 ? segments[1] : "";
    }

    /** The first segment as Spring MVC matches it: decoded, without path parameters. */
    private static String routedRoot(HttpServletRequest request) {
        return RequestPath.parse(request.getRequestURI(), request.getContextPath())
                .pathWithinApplication().elements().stream()
                .filter(PathContainer.PathSegment.class::isInstance)
                .map(element -> ((PathContainer.PathSegment) element).valueToMatch())
                .findFirst()
                .orElse("");
    }
}
