package dev.seatflow.payment.store;

import dev.seatflow.payment.domain.Decision;
import dev.seatflow.payment.domain.RefundMachine;
import dev.seatflow.payment.domain.RefundStatus;
import dev.seatflow.platform.work.LeaseClaims;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * The refund table. Status changes only here, from a machine {@link Decision}: R1 and R8 create the row, the
 * other methods apply R2 to R7 exactly as decided, each guarded by {@code version}.
 */
@Repository
public class RefundStore {

    /** An escalated refund as an operator lists it. */
    public record Escalated(UUID refundId, UUID paymentId, UUID bookingId, String reason, Instant escalatedAt,
                            long amountPaise, long reservedPaise) {
    }

    /** A refund as an admin lists it: no user id, no card. {@code reason} is why a stuck one was escalated. */
    public record Listed(UUID refundId, UUID bookingId, String status, long amountPaise, long feePaise, String trigger,
                         String reason, Instant createdAt, Instant escalatedAt) {
    }

    /** The slow poll of a FAILED_ESCALATED refund (RFC 0002 5.3). */
    public static final Duration ESCALATED_POLL = Duration.ofMinutes(15);
    private static final Duration GRACE = Duration.ofSeconds(5);

    private static final String WORK_COLUMNS = "r.refund_id, r.payment_id, r.booking_id, r.reference, r.status, "
            + "r.amount_paise, r.reserved_paise, r.provider_refund_id, r.version, r.retry_count, r.answered_attempts, "
            + "r.retry_provider_key, r.not_visible_count, p.provider_payment_id, p.correlation_id, p.trace_id";
    private static final String WORK_FROM = " FROM refund r JOIN payment p ON p.payment_id = r.payment_id ";
    /** Due work: every unsettled refund whose retry time came (a PENDING one carries its 5 s grace in it). */
    private static final String DUE = "status IN ('REQUESTED','PENDING','UNKNOWN','FAILED_ESCALATED') "
            + "AND next_retry_at <= clock_timestamp()";
    private static final RowMapper<RefundWork> WORK = (rs, n) -> new RefundWork(rs.getObject("refund_id", UUID.class),
            rs.getObject("payment_id", UUID.class), rs.getObject("booking_id", UUID.class), rs.getString("reference"),
            RefundStatus.valueOf(rs.getString("status")), rs.getLong("amount_paise"), rs.getLong("reserved_paise"),
            rs.getObject("provider_refund_id", UUID.class), rs.getLong("version"), rs.getInt("retry_count"),
            rs.getInt("answered_attempts"), rs.getObject("provider_payment_id", UUID.class),
            rs.getString("correlation_id"), rs.getString("trace_id"), rs.getString("retry_provider_key"),
            rs.getInt("not_visible_count"));

    private final JdbcTemplate jdbc;
    private final LeaseClaims leases;

    public RefundStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        this.leases = new LeaseClaims(jdbc);
    }

    public Optional<RefundRow> findByBooking(UUID bookingId) {
        return jdbc.query("SELECT refund_id, status, amount_paise FROM refund WHERE booking_id = ?",
                (rs, n) -> new RefundRow(rs.getObject("refund_id", UUID.class), rs.getString("status"),
                        rs.getLong("amount_paise")), bookingId).stream().findFirst();
    }

    /** The refund as an admin sees it. */
    public record Money(UUID refundId, String reference, String status, long amountPaise, long feePaise,
                        Integer slabPercent, String trigger, UUID ledgerTransactionId, String escalationReason) {
    }

    public Optional<Money> money(UUID bookingId) {
        return jdbc.query("SELECT refund_id, reference, status, amount_paise, fee_paise, slab_percent, trigger, "
                + "ledger_txn_id, escalation_reason FROM refund WHERE booking_id = ?",
                (rs, n) -> new Money(rs.getObject("refund_id", UUID.class), rs.getString("reference"),
                        rs.getString("status"), rs.getLong("amount_paise"), rs.getLong("fee_paise"),
                        (Integer) rs.getObject("slab_percent"), rs.getString("trigger"),
                        rs.getObject("ledger_txn_id", UUID.class), rs.getString("escalation_reason")),
                bookingId).stream().findFirst();
    }

    /** Inserts the refund in the state the creation decision targets. {@code requested} is audit only. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void insert(Decision decision, UUID refundId, UUID paymentId, UUID bookingId, long amountPaise,
                       Long requestedPaise, long reservedPaise, long feePaise, Integer slabPercent, String trigger,
                       String escalationReason) {
        if (decision.action() != Decision.Action.MOVE) {
            throw new IllegalArgumentException("a refund is created by R1 or R8");
        }
        String state = RefundMachine.target(decision.id()).name();
        jdbc.update("INSERT INTO refund (refund_id, payment_id, booking_id, reference, amount_paise, requested_paise, "
                + "reserved_paise, fee_paise, slab_percent, trigger, status, escalation_reason, escalated_at) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, CASE WHEN ?::text IS NULL THEN NULL ELSE now() END)",
                refundId, paymentId, bookingId, "refund:" + bookingId, amountPaise, requestedPaise, reservedPaise,
                feePaise, slabPercent, trigger, state, escalationReason, escalationReason);
    }

    // ---- reads ------------------------------------------------------------------------------------------------

    public Optional<RefundWork> work(UUID refundId) {
        return jdbc.query("SELECT " + WORK_COLUMNS + WORK_FROM + "WHERE r.refund_id = ?", WORK, refundId)
                .stream().findFirst();
    }

    /** Reads and row-locks the refund. Take the booking advisory lock and the payment row lock first. */
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<RefundWork> lockWork(UUID refundId) {
        return jdbc.query("SELECT " + WORK_COLUMNS + WORK_FROM + "WHERE r.refund_id = ? FOR UPDATE OF r", WORK, refundId)
                .stream().findFirst();
    }

    /** Same, by the booking (a webhook knows the reference, which is {@code refund:{bookingId}}). */
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<RefundWork> lockWorkByBooking(UUID bookingId) {
        return jdbc.query("SELECT " + WORK_COLUMNS + WORK_FROM + "WHERE r.booking_id = ? FOR UPDATE OF r", WORK,
                bookingId).stream().findFirst();
    }

    /** The booking and payment a refund belongs to, read before any lock so the locks are taken in order. */
    public Optional<UUID[]> ownersOf(UUID refundId) {
        return jdbc.query("SELECT booking_id, payment_id FROM refund WHERE refund_id = ?",
                (rs, n) -> new UUID[] {rs.getObject("booking_id", UUID.class), rs.getObject("payment_id", UUID.class)},
                refundId).stream().findFirst();
    }

    /** The id of the latest event that put this refund in front of the provider: the cause of a send, for metadata. */
    public Optional<String> causationEventId(UUID refundId) {
        return jdbc.query("SELECT event_id FROM outbox WHERE body->'payload'->>'refundId' = ? "
                + "AND body->>'type' IN ('RefundCreated','RefundRejected','RefundRetried') "
                + "ORDER BY id DESC LIMIT 1", (rs, n) -> rs.getString("event_id"), refundId.toString())
                .stream().findFirst();
    }

    /** Refunds that need a human, oldest first: persisted, so they stay listable whatever else happens. */
    public List<Escalated> escalated(int limit) {
        return jdbc.query("SELECT refund_id, payment_id, booking_id, escalation_reason, escalated_at, amount_paise, "
                + "reserved_paise FROM refund WHERE status = 'FAILED_ESCALATED' ORDER BY escalated_at NULLS FIRST, refund_id LIMIT ?",
                (rs, n) -> new Escalated(rs.getObject("refund_id", UUID.class), rs.getObject("payment_id", UUID.class),
                        rs.getObject("booking_id", UUID.class), rs.getString("escalation_reason"),
                        rs.getObject("escalated_at", OffsetDateTime.class) == null ? null
                        : rs.getObject("escalated_at", OffsetDateTime.class).toInstant(), rs.getLong("amount_paise"),
                        rs.getLong("reserved_paise")), limit);
    }

    /** Every refund: the ones that wait for a person first (longest waiting first), then newest first. */
    public List<Listed> recent(int limit, long offset) {
        return jdbc.query("SELECT refund_id, booking_id, status, amount_paise, fee_paise, trigger, escalation_reason, "
                + "created_at, escalated_at FROM refund ORDER BY status <> 'FAILED_ESCALATED', "
                + "CASE WHEN status = 'FAILED_ESCALATED' THEN escalated_at END NULLS FIRST, "
                + "created_at DESC, refund_id LIMIT ? OFFSET ?",
                (rs, n) -> new Listed(rs.getObject("refund_id", UUID.class), rs.getObject("booking_id", UUID.class),
                        rs.getString("status"), rs.getLong("amount_paise"), rs.getLong("fee_paise"),
                        rs.getString("trigger"), rs.getString("escalation_reason"),
                        instant(rs.getObject("created_at", OffsetDateTime.class)),
                        instant(rs.getObject("escalated_at", OffsetDateTime.class))), limit, offset);
    }

    private static Instant instant(OffsetDateTime at) {
        return at == null ? null : at.toInstant();
    }

    // ---- worker: claims and scheduling (no status is written by these) ----------------------------------------

    public List<UUID> claimDue(String owner, Duration lease, int limit) {
        return leases.claim("refund", "refund_id", DUE, owner, lease, limit);
    }

    public boolean extendLease(UUID refundId, String owner, Duration lease) {
        return leases.extend("refund", "refund_id", refundId, owner, lease);
    }

    public boolean leaseHeld(UUID refundId, String owner) {
        return leases.stillHeld("refund", "refund_id", refundId, owner);
    }

    public void releaseLease(UUID refundId, String owner) {
        leases.release("refund", "refund_id", refundId, owner);
    }

    /** Schedules the next attempt and ends the lease, only for the lease holder (a stale worker changes nothing). */
    public void defer(UUID refundId, String owner, Duration delay) {
        jdbc.update("UPDATE refund SET retry_count = retry_count + 1, "
                + "next_retry_at = clock_timestamp() + make_interval(secs => ?), lease_owner = NULL, "
                + "lease_expires_at = NULL WHERE refund_id = ? AND lease_owner = ?",
                delay.toMillis() / 1000.0, refundId, owner);
    }

    /** Counts one answer of the provider (an uncertain one) toward the 20 attempts of R6; returns the new count. */
    @Transactional(propagation = Propagation.MANDATORY)
    public int countAnswered(UUID refundId) {
        return jdbc.queryForObject("UPDATE refund SET answered_attempts = answered_attempts + 1 "
                + "WHERE refund_id = ? RETURNING answered_attempts", Integer.class, refundId);
    }

    /**
     * Counts a query that found no provider refund for a PENDING one (the create answered but the refund is not
     * visible by reference); returns the new count. Reset by {@link #clearNotVisible} once the refund is seen.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public int countNotVisible(UUID refundId) {
        return jdbc.queryForObject("UPDATE refund SET not_visible_count = not_visible_count + 1 "
                + "WHERE refund_id = ? RETURNING not_visible_count", Integer.class, refundId);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void clearNotVisible(UUID refundId) {
        jdbc.update("UPDATE refund SET not_visible_count = 0 WHERE refund_id = ? AND not_visible_count > 0", refundId);
    }

    /** The admin's provider key of an R7 retry, stored with the R7 commit so a lost dispatch is finished by the worker. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void rememberRetryKey(UUID refundId, String providerKey) {
        jdbc.update("UPDATE refund SET retry_provider_key = ? WHERE refund_id = ?", providerKey, refundId);
    }

    /** The provider answered the admin's retry: the key has done its job. Only clears the key it was given. */
    public void clearRetryKey(UUID refundId, String providerKey) {
        jdbc.update("UPDATE refund SET retry_provider_key = NULL WHERE refund_id = ? AND retry_provider_key = ?",
                refundId, providerKey);
    }

    /** Remembers the provider's own refund id, the first time it is seen; it is what a retry is sent to. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void recordProviderRefund(UUID refundId, UUID providerRefundId) {
        if (providerRefundId != null) {
            jdbc.update("UPDATE refund SET provider_refund_id = coalesce(provider_refund_id, ?) WHERE refund_id = ?",
                    providerRefundId, refundId);
        }
    }

    /** Unsettled refunds older than an hour that were not yet alerted (candidates; {@link #markSlowAlerted} decides). */
    public List<UUID> slowUnsettled(int limit) {
        return jdbc.queryForList("SELECT refund_id FROM refund WHERE status <> 'SETTLED' AND slow_alerted_at IS NULL "
                + "AND created_at < clock_timestamp() - interval '1 hour' ORDER BY created_at LIMIT ?", UUID.class,
                limit);
    }

    /** True for exactly one caller per refund: the one that may raise the alert. */
    public boolean markSlowAlerted(UUID refundId) {
        return jdbc.update("UPDATE refund SET slow_alerted_at = clock_timestamp() "
                + "WHERE refund_id = ? AND slow_alerted_at IS NULL", refundId) == 1;
    }

    // ---- status moves: each takes the machine's Decision and applies exactly that transition ----

    /** R2 (REQUESTED or UNKNOWN, a send) and R3 (UNKNOWN, found processing): PENDING. The lease stays; 5 s grace. */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean toPending(Decision decision, RefundWork w) {
        boolean ok = decision.action() == Decision.Action.MOVE
                && ("R2".equals(decision.id()) || "R3".equals(decision.id()));
        if (!ok) throw wrong(decision, "R2 or R3");
        return jdbc.update("UPDATE refund SET status = 'PENDING', "
                + "next_retry_at = clock_timestamp() + make_interval(secs => ?), version = version + 1 "
                + "WHERE refund_id = ? AND status = ? AND version = ?", GRACE.toMillis() / 1000.0, w.refundId(),
                w.status().name(), w.version()) == 1;
    }

    /** R4: PENDING to UNKNOWN. The next query is due after {@code retryIn}; the lease ends. */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean toUnknown(Decision decision, RefundWork w, Duration retryIn) {
        if (decision.action() != Decision.Action.MOVE || !"R4".equals(decision.id())) throw wrong(decision, "R4");
        return jdbc.update("UPDATE refund SET status = 'UNKNOWN', retry_count = retry_count + 1, "
                + "next_retry_at = clock_timestamp() + make_interval(secs => ?), lease_owner = NULL, "
                + "lease_expires_at = NULL, version = version + 1 WHERE refund_id = ? AND status = ? AND version = ?",
                retryIn.toMillis() / 1000.0, w.refundId(), w.status().name(), w.version()) == 1;
    }

    /**
     * R5: SETTLED, only on a matched posted record. The caller moves the amount from reserved to refunded on the
     * payment in the same transaction and rolls both back when this returns false.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean toSettled(Decision decision, RefundWork w, UUID ledgerTxnId) {
        if (decision.action() != Decision.Action.MOVE || !"R5".equals(decision.id())) throw wrong(decision, "R5");
        return jdbc.update("UPDATE refund SET status = 'SETTLED', reserved_paise = 0, ledger_txn_id = ?, "
                + "retry_provider_key = NULL, next_retry_at = NULL, lease_owner = NULL, lease_expires_at = NULL, version = version + 1 "
                + "WHERE refund_id = ? AND status = ? AND version = ?", ledgerTxnId, w.refundId(), w.status().name(),
                w.version()) == 1;
    }

    /** R6: FAILED_ESCALATED. The cap stays reserved; the refund is queried every 15 minutes from now on. */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean toEscalated(Decision decision, RefundWork w, String reason) {
        if (decision.action() != Decision.Action.MOVE || !"R6".equals(decision.id())) throw wrong(decision, "R6");
        return jdbc.update("UPDATE refund SET status = 'FAILED_ESCALATED', retry_provider_key = NULL, escalation_reason = ?, "
                + "escalated_at = clock_timestamp(), next_retry_at = clock_timestamp() + make_interval(secs => ?), "
                + "lease_owner = NULL, lease_expires_at = NULL, version = version + 1 "
                + "WHERE refund_id = ? AND status = ? AND version = ?", reason, ESCALATED_POLL.toMillis() / 1000.0,
                w.refundId(), w.status().name(), w.version()) == 1;
    }

    /**
     * R7: FAILED_ESCALATED to PENDING by an admin retry. {@code reserved_paise} becomes the amount (the caller
     * reserved the missing part on the payment first), attempts start again, the escalation is cleared.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean toRetried(Decision decision, RefundWork w) {
        if (decision.action() != Decision.Action.MOVE || !"R7".equals(decision.id())) throw wrong(decision, "R7");
        return jdbc.update("UPDATE refund SET status = 'PENDING', reserved_paise = amount_paise, answered_attempts = 0, "
                + "retry_count = 0, not_visible_count = 0, escalation_reason = NULL, escalated_at = NULL, "
                + "next_retry_at = clock_timestamp() + make_interval(secs => ?), lease_owner = NULL, "
                + "lease_expires_at = NULL, version = version + 1 WHERE refund_id = ? AND status = ? AND version = ?",
                GRACE.toMillis() / 1000.0, w.refundId(), w.status().name(), w.version()) == 1;
    }

    private static IllegalStateException wrong(Decision decision, String expected) {
        return new IllegalStateException("expected " + expected + " but the machine said " + decision.action()
                + " " + decision.id() + " " + decision.effect());
    }
}
