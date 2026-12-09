package dev.seatflow.payment.store;

import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** The {@code admin_request} table: what an admin's idempotency key already did, with the answer it got. */
@Repository
public class AdminRequestStore {

    /** A stored request. {@code responseJson} is the exact body that was answered. */
    public record Stored(String requestHash, int responseStatus, String responseJson) {
    }

    private final JdbcTemplate jdbc;

    public AdminRequestStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Serialises requests of one admin and key until the transaction ends, so a double click runs the work once. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void lock(String adminId, String key) {
        jdbc.queryForObject("SELECT pg_advisory_xact_lock(hashtextextended('admin-request:' || ? || ':' || ?, 0))::text",
                String.class, adminId, key);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<Stored> find(String adminId, String key) {
        return jdbc.query("SELECT request_hash, response_status, response::text AS response FROM admin_request "
                + "WHERE admin_id = ? AND idempotency_key = ?",
                (rs, n) -> new Stored(rs.getString("request_hash"), rs.getInt("response_status"),
                        rs.getString("response")), adminId, key).stream().findFirst();
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void insert(String adminId, String key, String requestHash, int status, String responseJson) {
        jdbc.update("INSERT INTO admin_request (admin_id, idempotency_key, request_hash, response_status, response) "
                + "VALUES (?, ?, ?, ?, ?::jsonb)", adminId, key, requestHash, status, responseJson);
    }
}
