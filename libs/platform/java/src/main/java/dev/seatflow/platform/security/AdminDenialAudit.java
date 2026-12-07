package dev.seatflow.platform.security;

/**
 * A service declares a bean of this type to audit refused admin requests (project-rules.md section 10).
 * Called on the request thread, outside any transaction, so an implementation that writes to the
 * outbox opens its own. Whatever it throws is logged and the response stays 403.
 */
@FunctionalInterface
public interface AdminDenialAudit {

    void denied(AdminDenial denial);
}
