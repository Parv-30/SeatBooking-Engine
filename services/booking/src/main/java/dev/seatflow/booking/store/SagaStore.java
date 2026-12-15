package dev.seatflow.booking.store;

import dev.seatflow.booking.domain.Saga;
import dev.seatflow.booking.domain.SagaStatus;
import dev.seatflow.booking.domain.Step;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * The persisted step of each saga (RFC 0002 section 6.7): which remote step is due, its retry count, next retry
 * time and lease. Written in the same transaction as the booking transition that schedules the step. It never
 * writes the booking table. {@code done}, {@code retry} and {@code stuck} name the step and the lease owner they
 * worked on, so a stale worker (one whose step was replaced or whose lease another worker took) changes nothing.
 */
@Repository
public class SagaStore {

    /** One claimed unit of work: what a lease holder must run. */
    public record Claimed(UUID bookingId, Saga saga, Step step, int retryCount, String releaseReason,
            Instant deadlineAt) {
    }

    /**
     * The step this worker may write: it is the current step, still live (ACTIVE, or STUCK past its deadline but
     * still retried, which has a retry time; a step stopped for a person has none), and not leased to another worker.
     */
    private static final String OWNS = "booking_id = ? AND step = ? "
            + "AND (status = 'ACTIVE' OR (status = 'STUCK' AND next_retry_at IS NOT NULL)) "
            + "AND (lease_owner IS NULL OR lease_owner = ?)";

    private static final String RETURNING = "RETURNING booking_id, saga, step, retry_count, release_reason, deadline_at";

    private static final RowMapper<Claimed> CLAIMED = (rs, n) -> {
        OffsetDateTime deadline = rs.getObject("deadline_at", OffsetDateTime.class);
        return new Claimed(rs.getObject("booking_id", UUID.class), Saga.valueOf(rs.getString("saga")),
                Step.valueOf(rs.getString("step")), rs.getInt("retry_count"), rs.getString("release_reason"),
                deadline == null ? null : deadline.toInstant());
    };

    private final JdbcTemplate jdbc;

    private final SagaWake wake;

    public SagaStore(JdbcTemplate jdbc, SagaWake wake) {
        this.jdbc = jdbc;
        this.wake = wake;
    }

    /**
     * Gives the lease back unrun (a claimed step this worker will not start: it waited too long for a thread, or the
     * service is stopping). Only the holder's own lease is cleared; the retry time and count are untouched, so the step is
     * due again at once for any worker.
     */
    public boolean release(UUID bookingId, Step step, String owner) {
        return jdbc.update("UPDATE saga_state SET lease_owner = NULL, lease_expires_at = NULL, version = version + 1 "
                + "WHERE booking_id = ? AND step = ? AND lease_owner = ?", bookingId, step.name(), owner) == 1;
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
                + "deadline_at = EXCLUDED.deadline_at, retry_count = 0, next_retry_at = clock_timestamp(), "
                + "last_error_code = NULL, lease_owner = NULL, lease_expires_at = NULL, "
                + "version = saga_state.version + 1",
                bookingId, saga.name(), step.name(), SagaStatus.ACTIVE.name(), releaseReason, at(deadline));
        if (step == Step.CONFIRM_SEATS) {
            // the settlement is the one step with no request waiting on it (the consumer scheduled it): run it now
            wake.afterCommit();
        }
    }

    /** {@link #claimDue(String, Duration, int, Collection)} over every step. */
    public List<Claimed> claimDue(String owner, Duration lease, int limit) {
        return claimDue(owner, lease, limit, List.of(Step.values()));
    }

    /**
     * Leases up to {@code limit} due steps of the given kinds (retry time reached, no live lease) to {@code owner} for
     * {@code lease}, in one statement with {@code FOR UPDATE SKIP LOCKED}: concurrent claimers never get the same row
     * and never wait for each other. An expired lease is claimable again. A step marked STUCK past its deadline is
     * still due (transient steps keep retrying); one stopped for a person has no retry time and is never claimed.
     */
    public List<Claimed> claimDue(String owner, Duration lease, int limit, Collection<Step> steps) {
        if (steps.isEmpty()) {
            return List.of();
        }
        return jdbc.query("UPDATE saga_state SET lease_owner = ?, "
                + "lease_expires_at = clock_timestamp() + ? * interval '1 millisecond', version = version + 1 "
                + "WHERE booking_id IN (SELECT booking_id FROM saga_state WHERE status IN ('ACTIVE', 'STUCK') "
                + "AND next_retry_at <= clock_timestamp() AND step = ANY (?) "
                + "AND (lease_expires_at IS NULL OR lease_expires_at < clock_timestamp()) "
                + "ORDER BY next_retry_at LIMIT ? FOR UPDATE SKIP LOCKED) " + RETURNING, CLAIMED,
                owner, lease.toMillis(), steps.stream().map(Step::name).toArray(String[]::new), limit);
    }

    /** Leases this booking's step to {@code owner} if it is due and free, as {@link #claimDue} does. */
    public Optional<Claimed> claim(UUID bookingId, String owner, Duration lease, Collection<Step> steps) {
        if (steps.isEmpty()) {
            return Optional.empty();
        }
        return jdbc.query("UPDATE saga_state SET lease_owner = ?, "
                + "lease_expires_at = clock_timestamp() + ? * interval '1 millisecond', version = version + 1 "
                + "WHERE booking_id = ? AND status IN ('ACTIVE', 'STUCK') AND next_retry_at <= clock_timestamp() "
                + "AND step = ANY (?) AND (lease_expires_at IS NULL OR lease_expires_at < clock_timestamp()) "
                + RETURNING, CLAIMED, owner, lease.toMillis(), bookingId,
                steps.stream().map(Step::name).toArray(String[]::new)).stream().findFirst();
    }

    /**
     * RFC 0002 6.7, the confirm sweep: a booking whose settlement is older than {@code age} and still waits for Seat has
     * its confirm step made due now, whatever back-off it was in. A step stopped for a person (no retry time) or one a
     * worker holds is left alone.
     *
     * @return how many steps were pulled forward
     */
    public int redriveConfirms(Duration age, int limit) {
        return jdbc.update("UPDATE saga_state SET next_retry_at = clock_timestamp(), version = version + 1 "
                + "WHERE booking_id IN (SELECT s.booking_id FROM saga_state s JOIN booking b USING (booking_id) "
                + "WHERE b.status = 'CONFIRMING_SEATS' AND b.payment_settled_at < now() - ? * interval '1 millisecond' "
                + "AND s.step = 'CONFIRM_SEATS' AND s.status IN ('ACTIVE', 'STUCK') AND s.next_retry_at > now() "
                + "AND (s.lease_expires_at IS NULL OR s.lease_expires_at < now()) "
                + "ORDER BY s.next_retry_at LIMIT ? FOR UPDATE OF s SKIP LOCKED)", age.toMillis(), limit);
    }

    /** A step newly marked overdue. */
    public record Overdue(UUID bookingId, Step step) {
    }

    /**
     * RFC 0002 6.7: an ACTIVE step more than {@code grace} past its deadline becomes STUCK (alerted by the caller).
     * Only the status changes: the booking is untouched, the retry time stays, so a transient step keeps retrying.
     */
    public List<Overdue> markOverdueStuck(Duration grace) {
        return jdbc.query("UPDATE saga_state SET status = 'STUCK', last_error_code = coalesce(last_error_code, 'DEADLINE_PASSED'), "
                + "version = version + 1 WHERE status = 'ACTIVE' AND deadline_at IS NOT NULL "
                + "AND deadline_at + ? * interval '1 millisecond' < clock_timestamp() RETURNING booking_id, step",
                (rs, n) -> new Overdue(rs.getObject("booking_id", UUID.class), Step.valueOf(rs.getString("step"))),
                grace.toMillis());
    }

    /** How many steps are STUCK now, by step kind (the standing signal behind the {@code saga_stuck_current} gauge). */
    public Map<Step, Long> countStuck() {
        Map<Step, Long> counts = new EnumMap<>(Step.class);
        jdbc.query("SELECT step, count(*) AS n FROM saga_state WHERE status = 'STUCK' GROUP BY step",
                (org.springframework.jdbc.core.RowCallbackHandler) rs ->
                        counts.put(Step.valueOf(rs.getString("step")), rs.getLong("n")));
        return counts;
    }

    /** Up to {@code limit} STUCK steps (oldest first) for an alert line: booking, step and the last error. */
    public List<String> stuckSample(int limit) {
        return jdbc.queryForList("SELECT booking_id || ':' || step || ':' || coalesce(last_error_code, '') "
                + "FROM saga_state WHERE status = 'STUCK' ORDER BY booking_id LIMIT ?", String.class, limit);
    }

    /**
     * The operator's "retry this step" (no HTTP endpoint yet): a STUCK step of {@code step} becomes ACTIVE and due now,
     * with the retry count reset and no lease. Conditional on STUCK and on the step kind, so it cannot touch a live
     * or finished step. The caller must have fixed whatever stuck it (for a release: the booking's ownership versions).
     * Danger: a STUCK release of CONFIRMED seats (a cancellation whose release was refused) keeps the seats sold for
     * ever, because Seat expires only PENDING_PAYMENT rows; requeueing without fixing the cause just gets stuck again.
     *
     * @return false if the step is not STUCK (or is another step now)
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean requeue(UUID bookingId, Step step) {
        return jdbc.update("UPDATE saga_state SET status = 'ACTIVE', retry_count = 0, next_retry_at = clock_timestamp(), "
                + "lease_owner = NULL, lease_expires_at = NULL, version = version + 1 "
                + "WHERE booking_id = ? AND step = ? AND status = 'STUCK'", bookingId, step.name()) == 1;
    }

    /** The reason the current step was scheduled with (a release's reason), or null. */
    public String releaseReason(UUID bookingId) {
        return jdbc.query("SELECT release_reason FROM saga_state WHERE booking_id = ?",
                (rs, n) -> rs.getString("release_reason"), bookingId).stream().findFirst().orElse(null);
    }

    /** The step finished: remembered as the last good step, nothing is due. False if it is no longer this worker's active step. */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean done(UUID bookingId, Step step, String owner) {
        return jdbc.update("UPDATE saga_state SET status = ?, last_ok_step = step, last_error_code = NULL, "
                + "lease_owner = NULL, lease_expires_at = NULL, version = version + 1 WHERE " + OWNS,
                SagaStatus.DONE.name(), bookingId, step.name(), owner) == 1;
    }

    /**
     * The step's goal was reached by whoever applied it (the step itself or an event saying the same), so it is done
     * whoever holds it, also when it was STUCK. The caller holds the booking row lock.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void finish(UUID bookingId, Step step) {
        jdbc.update("UPDATE saga_state SET status = ?, last_ok_step = step, last_error_code = NULL, "
                + "lease_owner = NULL, lease_expires_at = NULL, version = version + 1 "
                + "WHERE booking_id = ? AND step = ? AND status <> ?",
                SagaStatus.DONE.name(), bookingId, step.name(), SagaStatus.DONE.name());
    }

    /** The step failed this time: count it, record why, make it due again after {@code delay} (database clock). */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean retry(UUID bookingId, Step step, String owner, String code, Duration delay) {
        return jdbc.update("UPDATE saga_state SET retry_count = retry_count + 1, last_error_code = ?, "
                + "next_retry_at = clock_timestamp() + ? * interval '1 millisecond', lease_owner = NULL, "
                + "lease_expires_at = NULL, version = version + 1 WHERE " + OWNS,
                code, delay.toMillis(), bookingId, step.name(), owner) == 1;
    }

    /** The step needs a person: stop retrying (no retry time, never claimed again) and keep the reason; an alert watches these rows. */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean stuck(UUID bookingId, Step step, String owner, String code) {
        return jdbc.update("UPDATE saga_state SET status = ?, last_error_code = ?, next_retry_at = NULL, "
                + "lease_owner = NULL, lease_expires_at = NULL, version = version + 1 WHERE " + OWNS,
                SagaStatus.STUCK.name(), code, bookingId, step.name(), owner) == 1;
    }

    private static OffsetDateTime at(Instant instant) {
        return instant == null ? null : OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
