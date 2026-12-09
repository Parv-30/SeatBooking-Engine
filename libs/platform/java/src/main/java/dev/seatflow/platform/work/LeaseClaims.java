package dev.seatflow.platform.work;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Claims due rows for one worker with a time-limited lease, so sweepers on several replicas never
 * take the same row ({@code FOR UPDATE SKIP LOCKED}). The table needs {@code lease_owner},
 * {@code lease_expires_at} and {@code next_retry_at}. A crashed worker's lease simply expires.
 *
 * <p>Table, column and {@code dueSql} are spliced into the statement: pass constants, never input.
 */
public final class LeaseClaims {

    private static final Pattern IDENTIFIER = Pattern.compile("[a-z_][a-z0-9_]*(\\.[a-z_][a-z0-9_]*)?");

    private final JdbcTemplate jdbc;

    public LeaseClaims(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Claims up to {@code limit} due, unleased (or lease-expired) rows, oldest retry first. */
    public List<UUID> claim(String table, String idColumn, String dueSql, String owner, Duration lease, int limit) {
        identifier(table);
        identifier(idColumn);
        if (dueSql == null || dueSql.isBlank() || owner == null || owner.isBlank()
                || lease.isZero() || lease.isNegative() || limit < 1) {
            throw new IllegalArgumentException("lease claim: dueSql, owner, a positive lease and limit are required");
        }
        String sql = "UPDATE " + table + " SET lease_owner = ?, lease_expires_at = now() + make_interval(secs => ?) "
                + "WHERE " + idColumn + " IN (SELECT " + idColumn + " FROM " + table
                + " WHERE (" + dueSql + ") AND (lease_expires_at IS NULL OR lease_expires_at < now()) "
                + "ORDER BY next_retry_at NULLS FIRST LIMIT ? FOR UPDATE SKIP LOCKED) "
                + "RETURNING " + idColumn;
        return jdbc.queryForList(sql, UUID.class, owner, lease.toMillis() / 1000.0, limit);
    }

    /** Ends the lease early; does nothing if another owner has meanwhile claimed the row. */
    public void release(String table, String idColumn, UUID id, String owner) {
        identifier(table);
        identifier(idColumn);
        jdbc.update("UPDATE " + table + " SET lease_owner = NULL, lease_expires_at = NULL WHERE "
                + idColumn + " = ? AND lease_owner = ?", id, owner);
    }

    private static void identifier(String name) {
        if (name == null || !IDENTIFIER.matcher(name).matches()) {
            throw new IllegalArgumentException("lease claim: not an identifier");
        }
    }
}
