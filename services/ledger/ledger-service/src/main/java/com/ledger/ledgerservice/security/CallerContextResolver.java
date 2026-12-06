package com.ledger.ledgerservice.security;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpHeaders;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.support.WebDataBinderFactory;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.method.support.ModelAndViewContainer;

import java.util.Collection;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Builds the request's {@link CallerContext} (cached as a request attribute, so it is decoded
 * at most once per request) and injects it into any controller method parameter of that type.
 *
 * <ul>
 *   <li>No {@code Authorization} header: {@link CallerContext#INTERNAL}.</li>
 *   <li>{@code Authorization: Bearer <jwt>} that verifies: USER/ADMIN with
 *       {@code username = preferred_username}, {@code roles = realm_access.roles}.</li>
 *   <li>Anything else (not Bearer, bad signature, wrong issuer, expired, no
 *       {@code preferred_username}): {@link InvalidTokenException} -> 401. A present-but-bad
 *       header is never downgraded to INTERNAL.</li>
 * </ul>
 */
@Component
public class CallerContextResolver implements HandlerMethodArgumentResolver {

    static final String REQUEST_ATTRIBUTE = CallerContextResolver.class.getName() + ".CALLER";
    private static final String BEARER_PREFIX = "Bearer ";

    private final JwtDecoder jwtDecoder;

    public CallerContextResolver(JwtDecoder jwtDecoder) {
        this.jwtDecoder = jwtDecoder;
    }

    @Override
    public boolean supportsParameter(MethodParameter parameter) {
        return CallerContext.class.equals(parameter.getParameterType());
    }

    @Override
    public Object resolveArgument(MethodParameter parameter, ModelAndViewContainer mavContainer,
                                  NativeWebRequest webRequest, WebDataBinderFactory binderFactory) {
        HttpServletRequest request = webRequest.getNativeRequest(HttpServletRequest.class);
        if (request == null) {
            return resolve(webRequest.getHeader(HttpHeaders.AUTHORIZATION));
        }
        Object cached = request.getAttribute(REQUEST_ATTRIBUTE);
        if (cached instanceof CallerContext caller) {
            return caller;
        }
        CallerContext caller = resolve(request.getHeader(HttpHeaders.AUTHORIZATION));
        request.setAttribute(REQUEST_ATTRIBUTE, caller);
        return caller;
    }

    public CallerContext resolve(String authorizationHeader) {
        if (authorizationHeader == null) {
            return CallerContext.INTERNAL;
        }
        if (authorizationHeader.length() <= BEARER_PREFIX.length()
                || !authorizationHeader.regionMatches(true, 0, BEARER_PREFIX, 0, BEARER_PREFIX.length())) {
            throw new InvalidTokenException("Authorization header must be a Bearer token");
        }
        String token = authorizationHeader.substring(BEARER_PREFIX.length()).trim();
        Jwt jwt;
        try {
            jwt = jwtDecoder.decode(token);
        } catch (BadJwtException e) {
            throw new InvalidTokenException("Invalid or expired token");
        } catch (JwtException e) {
            throw new TokenVerificationUnavailableException("Unable to verify token right now", e);
        }
        String username = jwt.getClaimAsString("preferred_username");
        if (username == null || username.isBlank()) {
            throw new InvalidTokenException("Token has no preferred_username claim");
        }
        return CallerContext.authenticated(username, realmRoles(jwt));
    }

    private static Set<String> realmRoles(Jwt jwt) {
        Object realmAccess = jwt.getClaims().get("realm_access");
        if (realmAccess instanceof Map<?, ?> map && map.get("roles") instanceof Collection<?> roles) {
            return roles.stream().map(String::valueOf).collect(Collectors.toUnmodifiableSet());
        }
        return Set.of();
    }
}
