package dev.seatflow.notification;

import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * The {@code notification} table: {@code PENDING} -> {@code SENT} or {@code UNDELIVERABLE}. Every change after the
 * insert is made by the worker that holds the lease ({@code lease_owner}), and ends the lease.
 */
@Repository
public class NotificationStore {

    /** A claimed row. */
    public record Pending(UUID id, UUID bookingId, NotificationKind kind, int retryCount, String correlationId,
            String traceId) {
    }

    private final JdbcTemplate jdbc;

    public NotificationStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Records that a mail is owed; does nothing when the booking already has one of this kind. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void add(UUID bookingId, NotificationKind kind, String correlationId, String traceId) {
        jdbc.update("INSERT INTO notification (booking_id, kind, correlation_id, trace_id) VALUES (?, ?, ?, ?) "
                + "ON CONFLICT (booking_id, kind) DO NOTHING", bookingId, kind.name(), correlationId, traceId);
    }

    public Optional<Pending> pending(UUID id) {
        return jdbc.query("SELECT id, booking_id, kind, retry_count, correlation_id, trace_id FROM notification "
                + "WHERE id = ? AND status = 'PENDING'", (rs, n) -> new Pending(rs.getObject("id", UUID.class),
                        rs.getObject("booking_id", UUID.class), NotificationKind.valueOf(rs.getString("kind")),
                        rs.getInt("retry_count"), rs.getString("correlation_id"), rs.getString("trace_id")), id)
                .stream().findFirst();
    }

    /** The mail went out (or was found to be no longer wanted): nothing more is due. */
    public void sent(UUID id, String owner) {
        jdbc.update("UPDATE notification SET status = 'SENT', sent_at = now(), next_retry_at = NULL, "
                + "lease_owner = NULL, lease_expires_at = NULL WHERE id = ? AND lease_owner = ?", id, owner);
    }

    /**
     * The booking has no address a mail can go to, or the server refused it for good. The address never changes, so
     * retrying cannot help; putting a row back is a manual update to {@code PENDING} with {@code next_retry_at = now()}.
     */
    public void undeliverable(UUID id, String owner) {
        jdbc.update("UPDATE notification SET status = 'UNDELIVERABLE', next_retry_at = NULL, lease_owner = NULL, "
                + "lease_expires_at = NULL WHERE id = ? AND lease_owner = ?", id, owner);
    }

    public void retryLater(UUID id, String owner, Duration delay) {
        jdbc.update("UPDATE notification SET retry_count = retry_count + 1, "
                + "next_retry_at = clock_timestamp() + make_interval(secs => ?), lease_owner = NULL, "
                + "lease_expires_at = NULL WHERE id = ? AND lease_owner = ?", delay.toMillis() / 1000.0, id, owner);
    }
}
