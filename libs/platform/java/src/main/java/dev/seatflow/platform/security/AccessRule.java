package dev.seatflow.platform.security;

import java.util.Set;
import org.springframework.http.HttpMethod;

/**
 * An extra requirement a service declares as a bean. Rules only narrow: a request must satisfy the
 * default rules and every rule that matches it.
 *
 * @param method null for every method
 * @param path a path pattern such as {@code /admin/**}
 * @param roles when not empty, the caller needs one of these realm roles
 * @param callers when not empty, the token's {@code azp} must be one of these client ids
 */
public record AccessRule(HttpMethod method, String path, Set<String> roles, Set<String> callers) {

    public AccessRule {
        roles = Set.copyOf(roles);
        callers = Set.copyOf(callers);
        if (path == null || !path.startsWith("/")) {
            throw new IllegalArgumentException("an access rule needs a path");
        }
        if (roles.isEmpty() && callers.isEmpty()) {
            throw new IllegalArgumentException("an access rule needs roles or callers");
        }
    }

    public static AccessRule roles(HttpMethod method, String path, String... roles) {
        return new AccessRule(method, path, Set.of(roles), Set.of());
    }

    public static AccessRule callers(HttpMethod method, String path, String... callers) {
        return new AccessRule(method, path, Set.of(), Set.of(callers));
    }
}
