package dev.seatflow.booking.store;

import dev.seatflow.booking.domain.Saga;
import dev.seatflow.booking.domain.SagaStatus;
import dev.seatflow.booking.domain.Step;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * The persisted step of each saga (RFC 0002 section 6.7): which remote step is due, its retry count and next retry
 * time. Written in the same transaction as the booking transition that schedules the step. It never touches the
 * booking table; the lease columns are claimed by the sweeper work added with the checkout saga.
 */
@Repository
public class SagaStore {

    private final JdbcTemplate jdbc;

    public SagaStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Makes {@code step} due now for the booking: the first call inserts the row, a later one (the next step of the
     * same saga, or a new saga after a finished one) replaces it and clears the retry state and any lease.
     * {@code last_ok_step} is kept.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void schedule(UUID bookingId, Saga saga, Step step, String releaseReason, Instant deadline) {
        jdbc.update("INSERT INTO saga_state (booking_id, saga, step, status, release_reason, deadline_at) "
                + "VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT (booking_id) DO UPDATE SET saga = EXCLUDED.saga, "
                + "step = EXCLUDED.step, status = EXCLUDED.status, release_reason = EXCLUDED.release_reason, "
                + "deadline_at = EXCLUDED.deadline_at, retry_count = 0, next_retry_at = now(), last_error_code = NULL, "
                + "lease_owner = NULL, lease_expires_at = NULL, version = saga_state.version + 1",
                bookingId, saga.name(), step.name(), SagaStatus.ACTIVE.name(), releaseReason, at(deadline));
    }

    /** The step finished: it is remembered as the last good step and nothing is due. Answers false if it was not the active step. */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean done(UUID bookingId, Step step) {
        return jdbc.update("UPDATE saga_state SET status = ?, last_ok_step = step, last_error_code = NULL, "
                + "lease_owner = NULL, lease_expires_at = NULL, version = version + 1 "
                + "WHERE booking_id = ? AND step = ? AND status = ?",
                SagaStatus.DONE.name(), bookingId, step.name(), SagaStatus.ACTIVE.name()) == 1;
    }

    /** The step failed this time: count it, record why, and make it due again after {@code delay} (database clock). */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean retry(UUID bookingId, String code, Duration delay) {
        return jdbc.update("UPDATE saga_state SET retry_count = retry_count + 1, last_error_code = ?, "
                + "next_retry_at = clock_timestamp() + ? * interval '1 millisecond', lease_owner = NULL, "
                + "lease_expires_at = NULL, version = version + 1 WHERE booking_id = ? AND status = ?",
                code, delay.toMillis(), bookingId, SagaStatus.ACTIVE.name()) == 1;
    }

    /** The step needs a person: stop retrying and keep the reason; an alert watches these rows. */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean stuck(UUID bookingId, String code) {
        return jdbc.update("UPDATE saga_state SET status = ?, last_error_code = ?, lease_owner = NULL, "
                + "lease_expires_at = NULL, version = version + 1 WHERE booking_id = ? AND status = ?",
                SagaStatus.STUCK.name(), code, bookingId, SagaStatus.ACTIVE.name()) == 1;
    }

    private static OffsetDateTime at(Instant instant) {
        return instant == null ? null : OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
