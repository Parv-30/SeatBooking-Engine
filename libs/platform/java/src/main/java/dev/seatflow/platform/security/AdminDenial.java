package dev.seatflow.platform.security;

import java.util.Set;

/**
 * An authenticated request under {@code /admin/**} that was refused. Deliberately nothing else:
 * no query string, headers, body, name or email.
 *
 * @param actorId the token's subject
 * @param actorRoles the token's realm roles
 * @param path the request path as sent, without the query string
 */
public record AdminDenial(String actorId, Set<String> actorRoles, String method, String path, String correlationId) {}
