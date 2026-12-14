package dev.seatflow.gateway;

import org.springframework.http.server.PathContainer;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.server.resource.authentication.BearerTokenAuthenticationToken;
import org.springframework.security.oauth2.server.resource.web.server.authentication.ServerBearerTokenAuthenticationConverter;
import org.springframework.security.web.server.authentication.ServerAuthenticationConverter;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;
import reactor.core.publisher.Mono;

/**
 * A browser cannot set Authorization on a WebSocket, so the live seat feed offers the token as the subprotocol
 * {@code bearer.<jwt>} (Seat's feed package). Accepted on that one route only. Never logged.
 */
final class FeedTokenConverter implements ServerAuthenticationConverter {

    private static final PathPattern FEED = PathPatternParser.defaultInstance.parse("/v1/shows/{showId}/feed");
    private static final String PROTOCOLS = "Sec-WebSocket-Protocol";
    private final ServerAuthenticationConverter header = new ServerBearerTokenAuthenticationConverter();

    @Override
    public Mono<Authentication> convert(ServerWebExchange exchange) {
        return header.convert(exchange).switchIfEmpty(Mono.defer(() -> subprotocol(exchange)));
    }

    private Mono<Authentication> subprotocol(ServerWebExchange exchange) {
        var request = exchange.getRequest();
        if (!FEED.matches(PathContainer.parsePath(request.getPath().value()))) {
            return Mono.empty();
        }
        for (String line : request.getHeaders().getOrEmpty(PROTOCOLS)) {
            for (String value : line.split(",")) {
                String protocol = value.trim();
                if (protocol.startsWith("bearer.") && protocol.length() > 7) {
                    return Mono.just(new BearerTokenAuthenticationToken(protocol.substring(7)));
                }
            }
        }
        return Mono.empty();
    }
}
