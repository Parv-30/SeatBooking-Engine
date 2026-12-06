package com.ledger.ledgerservice.security;

import java.util.Set;

/**
 * Who is calling, resolved once per request by {@link CallerContextResolver} and injected into
 * controller methods as a parameter.
 *
 * <ul>
 *   <li>{@link Kind#INTERNAL}: the request carried NO {@code Authorization} header. Ledger is
 *       only reachable on the docker network / 127.0.0.1 and every external request comes
 *       through the API gateway, which always forwards the user's bearer token, so a request
 *       without one is a trusted service-to-service call (holds-service, gateway-simulator,
 *       scripts). Unrestricted.</li>
 *   <li>{@link Kind#USER}: a verified Keycloak token without the {@code admin} realm role.
 *       Scoped to accounts whose {@code owner_username} equals {@link #username()}.</li>
 *   <li>{@link Kind#ADMIN}: a verified token with the {@code admin} realm role. Unrestricted by
 *       ownership (clearing-account rules in TransactionController still apply).</li>
 * </ul>
 */
public record CallerContext(Kind kind, String username, Set<String> roles) {

    public static final String ADMIN_ROLE = "admin";

    public static final CallerContext INTERNAL = new CallerContext(Kind.INTERNAL, null, Set.of());

    public enum Kind { INTERNAL, USER, ADMIN }

    public CallerContext {
        roles = roles == null ? Set.of() : Set.copyOf(roles);
    }

    public static CallerContext authenticated(String username, Set<String> roles) {
        Set<String> safeRoles = roles == null ? Set.of() : roles;
        return new CallerContext(safeRoles.contains(ADMIN_ROLE) ? Kind.ADMIN : Kind.USER, username, safeRoles);
    }

    public boolean isInternal() {
        return kind == Kind.INTERNAL;
    }

    public boolean isAdmin() {
        return kind == Kind.ADMIN;
    }

    /** An authenticated end user WITHOUT the admin role: the only ownership-restricted kind. */
    public boolean isRestrictedUser() {
        return kind == Kind.USER;
    }

    /** INTERNAL or ADMIN: not subject to ownership scoping. */
    public boolean isUnrestricted() {
        return !isRestrictedUser();
    }
}
