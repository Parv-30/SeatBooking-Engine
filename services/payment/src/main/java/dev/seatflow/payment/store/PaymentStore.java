package dev.seatflow.payment.store;

import dev.seatflow.payment.domain.Decision;
import dev.seatflow.payment.domain.PaymentStatus;
import java.sql.ResultSet;
import java.sql.SQLException;
import dev.seatflow.platform.work.LeaseClaims;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** The payment table. Status changes only here, from a machine {@link Decision}. */
@Repository
public class PaymentStore {

    private static final String COLUMNS = "payment_id, booking_id, user_id, status, amount_paise, pay_by, "
            + "failure_code, ledger_txn_id, posted_paise, posted_currency, refund_on_settle, escalation_reason, "
            + "refunded_paise, refund_reserved_paise";

    private static final RowMapper<PaymentRow> ROW = PaymentStore::map;

    private static final String WORK_COLUMNS = COLUMNS + ", version, provider_payment_id, captured_at, retry_count, "
            + "correlation_id, trace_id";
    /** Due work: unleased rows whose retry time came; a CAPTURE_PENDING row only once its lease has expired. */
    private static final String DUE = "(status IN ('INITIATED','UNKNOWN','CAPTURED') "
            + "AND next_retry_at <= clock_timestamp()) OR status = 'CAPTURE_PENDING'";
    private static final RowMapper<PaymentWork> WORK = (rs, n) -> {
        OffsetDateTime capturedAt = rs.getObject("captured_at", OffsetDateTime.class);
        return new PaymentWork(map(rs, n), rs.getLong("version"), rs.getObject("provider_payment_id", UUID.class),
                capturedAt == null ? null : capturedAt.toInstant(), rs.getInt("retry_count"),
                rs.getString("correlation_id"), rs.getString("trace_id"));
    };

    private final JdbcTemplate jdbc;
    private final LeaseClaims leases;

    public PaymentStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        this.leases = new LeaseClaims(jdbc);
    }

    private static PaymentRow map(ResultSet rs, int n) throws SQLException {
        return new PaymentRow(rs.getObject("payment_id", UUID.class), rs.getObject("booking_id", UUID.class),
                rs.getString("user_id"), PaymentStatus.valueOf(rs.getString("status")), rs.getLong("amount_paise"),
                rs.getObject("pay_by", OffsetDateTime.class).toInstant(), rs.getString("failure_code"),
                rs.getObject("ledger_txn_id", UUID.class), (Long) rs.getObject("posted_paise"),
                rs.getString("posted_currency"), rs.getBoolean("refund_on_settle"), rs.getString("escalation_reason"),
                rs.getLong("refunded_paise"), rs.getLong("refund_reserved_paise"));
    }

    public Optional<PaymentRow> findByBooking(UUID bookingId) {
        return jdbc.query("SELECT " + COLUMNS + " FROM payment WHERE booking_id = ?", ROW, bookingId)
                .stream().findFirst();
    }

    /** The payment as an admin sees it: no user id and no card token. */
    public record Money(UUID paymentId, String status, long amountPaise, Long postedPaise, long refundedPaise,
                        UUID providerPaymentId, UUID ledgerTransactionId, String failureCode,
                        String escalationReason) {
    }

    public Optional<Money> money(UUID bookingId) {
        return jdbc.query("SELECT payment_id, status, amount_paise, posted_paise, refunded_paise, "
                + "provider_payment_id, ledger_txn_id, failure_code, escalation_reason FROM payment "
                + "WHERE booking_id = ?", (rs, n) -> new Money(rs.getObject("payment_id", UUID.class),
                rs.getString("status"), rs.getLong("amount_paise"), (Long) rs.getObject("posted_paise"),
                rs.getLong("refunded_paise"), rs.getObject("provider_payment_id", UUID.class),
                rs.getObject("ledger_txn_id", UUID.class), rs.getString("failure_code"),
                rs.getString("escalation_reason")), bookingId).stream().findFirst();
    }

    /** Reads and row-locks the booking's payment. Take the booking advisory lock first. */
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<PaymentRow> lockByBooking(UUID bookingId) {
        return jdbc.query("SELECT " + COLUMNS + " FROM payment WHERE booking_id = ? FOR UPDATE", ROW, bookingId)
                .stream().findFirst();
    }

    /**
     * Counts {@code paise} against the refund cap. The condition is the cap itself, so even a caller that forgot
     * the row lock cannot reserve past it.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void reserve(UUID paymentId, long paise) {
        if (tryReserve(paymentId, paise) != 1) {
            throw new IllegalStateException("refund cap changed under the payment lock");
        }
    }

    /** Like {@link #reserve} but answers the rows changed: 0 means it does not fit under the cap (an admin retry, R7). */
    @Transactional(propagation = Propagation.MANDATORY)
    public int tryReserve(UUID paymentId, long paise) {
        return jdbc.update("UPDATE payment SET refund_reserved_paise = refund_reserved_paise + ?, "
                + "version = version + 1 WHERE payment_id = ? "
                + "AND refunded_paise + refund_reserved_paise + ? <= coalesce(posted_paise, amount_paise)",
                paise, paymentId, paise);
    }

    /** R5: a refund of {@code amount} settled; {@code reserved} stops being reserved. The cap CHECK still holds. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void moveReservedToRefunded(UUID paymentId, long reserved, long amount) {
        int moved = jdbc.update("UPDATE payment SET refund_reserved_paise = refund_reserved_paise - ?, "
                + "refunded_paise = refunded_paise + ? WHERE payment_id = ?", reserved, amount, paymentId);
        if (moved != 1) {
            throw new IllegalStateException("payment missing for a settling refund");
        }
    }

    /** The provider's id of the payment, once learned from a status query; it never changes after that. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void recordProviderPaymentId(UUID paymentId, UUID providerPaymentId) {
        jdbc.update("UPDATE payment SET provider_payment_id = ? WHERE payment_id = ? AND provider_payment_id IS NULL",
                providerPaymentId, paymentId);
    }

    /** Bookings whose SETTLED payment is owed a refund that does not exist yet (refund_on_settle, no refund row). */
    public java.util.List<UUID> owedRefundBookings(int limit) {
        return jdbc.queryForList("SELECT p.booking_id FROM payment p WHERE p.status = 'SETTLED' AND p.refund_on_settle "
                + "AND NOT EXISTS (SELECT 1 FROM refund r WHERE r.booking_id = p.booking_id) "
                + "ORDER BY p.created_at LIMIT ?", UUID.class, limit);
    }

    /** The database clock: deadlines are judged on one clock, not on each replica's. */
    public java.time.Instant dbNow() {
        return jdbc.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class).toInstant();
    }

    /** P1: a new INITIATED payment. The card token is held only until the payment ends. */
    @Transactional(propagation = Propagation.MANDATORY)
    public PaymentRow insertInitiated(UUID bookingId, String userId, long amountPaise, java.time.Instant payBy,
                                      String cardToken, String correlationId, String traceId) {
        return jdbc.queryForObject("INSERT INTO payment (payment_id, booking_id, user_id, card_token, amount_paise, "
                + "pay_by, status, correlation_id, trace_id) VALUES (?, ?, ?, ?, ?, ?, 'INITIATED', ?, ?) "
                + "RETURNING " + COLUMNS, ROW, UUID.randomUUID(), bookingId, userId, cardToken, amountPaise,
                OffsetDateTime.ofInstant(payBy, java.time.ZoneOffset.UTC), correlationId, traceId);
    }

    /**
     * Applies the booking-closed decision of RFC 0002 5.2 to a row locked by the caller: P8 for INITIATED,
     * {@code refund_on_settle} (and an immediate worker pass for UNKNOWN) for the in-flight states. The
     * refund of a SETTLED payment (R1) is not done here.
     *
     * @return true when the payment moved to FAILED
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean applyBookingClosed(Decision decision, PaymentRow row) {
        switch (decision.action()) {
            case MOVE -> {
                if (!"P8".equals(decision.id())) {
                    throw new IllegalStateException("unexpected transition " + decision.id());
                }
                int moved = jdbc.update("UPDATE payment SET status = 'FAILED', failure_code = 'BOOKING_CLOSED', "
                        + "card_token = NULL, next_retry_at = NULL, lease_owner = NULL, lease_expires_at = NULL, "
                        + "version = version + 1 WHERE payment_id = ? AND status = 'INITIATED'", row.paymentId());
                if (moved != 1) {
                    throw new IllegalStateException("payment changed under its lock");
                }
                return true;
            }
            case FLAG -> {
                if (decision.effect() == Decision.Effect.SET_REFUND_ON_SETTLE) {
                    jdbc.update("UPDATE payment SET refund_on_settle = true, version = version + 1 "
                            + "WHERE payment_id = ? AND NOT refund_on_settle", row.paymentId());
                } else if (decision.effect() == Decision.Effect.CREATE_REFUND_R1) {
                    // A SETTLED payment whose booking is compensating: record durably that a refund is owed, so
                    // the refund sweep (Task 24) creates it even though this event is never reprocessed.
                    jdbc.update("UPDATE payment SET refund_on_settle = true, version = version + 1 "
                            + "WHERE payment_id = ? AND NOT refund_on_settle", row.paymentId());
                } else if (decision.effect() == Decision.Effect.SET_REFUND_ON_SETTLE_AND_RESOLVE) {
                    jdbc.update("UPDATE payment SET refund_on_settle = true, next_retry_at = clock_timestamp(), "
                            + "version = version + 1 WHERE payment_id = ?", row.paymentId());
                }
            }
            default -> {
                // STALE and the effects of other grid rows: nothing to write here
            }
        }
        return false;
    }

    // ---- worker: claims, reads and scheduling (no status is written by these) ----

    /**
     * Claims due payments for one worker (SKIP LOCKED, committed at once). A CAPTURE_PENDING row is claimable only
     * once its lease has expired, which is how a crash after the provider call was sent is found.
     */
    public List<UUID> claimDue(String owner, Duration lease, int limit) {
        return leases.claim("payment", "payment_id", DUE, owner, lease, limit);
    }

    /** Pushes the lease out; false when it was lost, in which case the caller stops. */
    public boolean extendLease(UUID paymentId, String owner, Duration lease) {
        return leases.extend("payment", "payment_id", paymentId, owner, lease);
    }

    public boolean leaseHeld(UUID paymentId, String owner) {
        return leases.stillHeld("payment", "payment_id", paymentId, owner);
    }

    public void releaseLease(UUID paymentId, String owner) {
        leases.release("payment", "payment_id", paymentId, owner);
    }

    /**
     * Schedules the next attempt and ends the lease, but only for the lease holder, so a stale worker never
     * overwrites a newer one's schedule.
     */
    public void defer(UUID paymentId, String owner, Duration delay) {
        jdbc.update("UPDATE payment SET retry_count = retry_count + 1, "
                + "next_retry_at = clock_timestamp() + make_interval(secs => ?), lease_owner = NULL, "
                + "lease_expires_at = NULL WHERE payment_id = ? AND lease_owner = ?",
                delay.toMillis() / 1000.0, paymentId, owner);
    }

    public Optional<PaymentWork> work(UUID paymentId) {
        return jdbc.query("SELECT " + WORK_COLUMNS + " FROM payment WHERE payment_id = ?", WORK, paymentId)
                .stream().findFirst();
    }

    /** Reads and row-locks the payment. Take the booking advisory lock first. */
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<PaymentWork> lockWork(UUID paymentId) {
        return jdbc.query("SELECT " + WORK_COLUMNS + " FROM payment WHERE payment_id = ? FOR UPDATE", WORK, paymentId)
                .stream().findFirst();
    }

    /** Reads and row-locks the booking's payment with its work columns. Take the booking advisory lock first. */
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<PaymentWork> lockWorkByBooking(UUID bookingId) {
        return jdbc.query("SELECT " + WORK_COLUMNS + " FROM payment WHERE booking_id = ? FOR UPDATE", WORK, bookingId)
                .stream().findFirst();
    }

    public Optional<UUID> bookingOf(UUID paymentId) {
        return jdbc.query("SELECT booking_id FROM payment WHERE payment_id = ?",
                (rs, n) -> rs.getObject("booking_id", UUID.class), paymentId).stream().findFirst();
    }

    /** The card token, held only until the payment ends; empty once it was cleared. Never log it. */
    public Optional<String> cardToken(UUID paymentId) {
        return jdbc.query("SELECT card_token FROM payment WHERE payment_id = ? AND card_token IS NOT NULL",
                (rs, n) -> rs.getString("card_token"), paymentId).stream().findFirst();
    }

    /** The id of the PaymentInitiated event: the cause of the charge, for the provider metadata. */
    public Optional<String> initiatedEventId(UUID paymentId) {
        return jdbc.query("SELECT event_id FROM outbox WHERE aggregate_id = ? AND body->>'type' = 'PaymentInitiated' "
                + "ORDER BY aggregate_seq LIMIT 1", (rs, n) -> rs.getString("event_id"), paymentId.toString())
                .stream().findFirst();
    }

    // ---- status moves: each takes the machine's Decision and applies exactly that transition ----

    /** P2: INITIATED -> CAPTURE_PENDING. The worker lease stays, so a crash is found when it expires. */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean toCapturePending(Decision decision, PaymentWork w) {
        if (decision.action() != Decision.Action.MOVE || !"P2".equals(decision.id())) throw wrong(decision, "P2");
        return jdbc.update("UPDATE payment SET status = 'CAPTURE_PENDING', version = version + 1 "
                + "WHERE payment_id = ? AND status = 'INITIATED' AND version = ?", w.paymentId(), w.version()) == 1;
    }

    /** P3: CAPTURE_PENDING or UNKNOWN -> CAPTURED. The 5 s grace before the status query starts here. */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean toCaptured(Decision decision, PaymentWork w, UUID providerPaymentId, UUID ledgerTxnId) {
        if (decision.action() != Decision.Action.MOVE || !"P3".equals(decision.id())) throw wrong(decision, "P3");
        return jdbc.update("UPDATE payment SET status = 'CAPTURED', provider_payment_id = coalesce(?, provider_payment_id), "
                + "ledger_txn_id = ?, captured_at = clock_timestamp(), retry_count = 0, "
                + "next_retry_at = clock_timestamp() + interval '5 seconds', lease_owner = NULL, "
                + "lease_expires_at = NULL, version = version + 1 "
                + "WHERE payment_id = ? AND status = ? AND version = ?", providerPaymentId, ledgerTxnId,
                w.paymentId(), w.status().name(), w.version()) == 1;
    }

    /** P4: CAPTURE_PENDING -> UNKNOWN. The next query is due after {@code retryIn}. */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean toUnknown(Decision decision, PaymentWork w, Duration retryIn) {
        if (decision.action() != Decision.Action.MOVE || !"P4".equals(decision.id())) throw wrong(decision, "P4");
        return jdbc.update("UPDATE payment SET status = 'UNKNOWN', retry_count = retry_count + 1, "
                + "next_retry_at = clock_timestamp() + make_interval(secs => ?), lease_owner = NULL, "
                + "lease_expires_at = NULL, version = version + 1 "
                + "WHERE payment_id = ? AND status = 'CAPTURE_PENDING' AND version = ?",
                retryIn.toMillis() / 1000.0, w.paymentId(), w.version()) == 1;
    }

    /** P5 and P8: to FAILED. Definitive: the card token is dropped and nothing is scheduled again. */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean toFailed(Decision decision, PaymentWork w, String failureCode) {
        boolean ok = decision.action() == Decision.Action.MOVE && ("P5".equals(decision.id()) || "P8".equals(decision.id()));
        if (!ok) throw wrong(decision, "P5 or P8");
        return jdbc.update("UPDATE payment SET status = 'FAILED', failure_code = ?, card_token = NULL, "
                + "next_retry_at = NULL, lease_owner = NULL, lease_expires_at = NULL, version = version + 1 "
                + "WHERE payment_id = ? AND status = ? AND version = ?", failureCode, w.paymentId(),
                w.status().name(), w.version()) == 1;
    }

    /**
     * P6, P7 and P9: to SETTLED, only on a matched posted record. {@code via} is the proof's source. P9 (a matched
     * record for a FAILED payment) also sets {@code refund_on_settle}: the money moved, so it goes back.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean toSettled(Decision decision, PaymentWork w, String via, UUID providerPaymentId, UUID ledgerTxnId) {
        boolean ok = decision.action() == Decision.Action.MOVE
                && ("P6".equals(decision.id()) || "P7".equals(decision.id()) || "P9".equals(decision.id()));
        if (!ok) throw wrong(decision, "P6, P7 or P9");
        return jdbc.update("UPDATE payment SET status = 'SETTLED', settled_via = ?, "
                + "provider_payment_id = coalesce(?, provider_payment_id), ledger_txn_id = ?, "
                + "captured_at = coalesce(captured_at, clock_timestamp()), card_token = NULL, next_retry_at = NULL, "
                + "verify_due_at = NULL, refund_on_settle = (refund_on_settle OR ?), "
                + "lease_owner = NULL, lease_expires_at = NULL, version = version + 1 "
                + "WHERE payment_id = ? AND status = ? AND version = ?", via, providerPaymentId, ledgerTxnId,
                "P9".equals(decision.id()), w.paymentId(), w.status().name(), w.version()) == 1;
    }

    /**
     * P10: the authenticated status query shows a posted record whose amount or currency differs. The payment is
     * CAPTURED with {@code escalation_reason = MISMATCH} for good: it never settles and ignores every later trigger.
     * {@code posted_paise} becomes the refund cap. The caller creates the refund in the same transaction.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean toMismatched(Decision decision, PaymentWork w, UUID providerPaymentId, UUID ledgerTxnId,
                                long postedPaise, String postedCurrency) {
        if (decision.action() != Decision.Action.QUARANTINE || decision.effect() != Decision.Effect.VERIFY_P10) {
            throw wrong(decision, "QUARANTINE VERIFY_P10");
        }
        return jdbc.update("UPDATE payment SET status = 'CAPTURED', escalation_reason = 'MISMATCH', "
                + "escalated_at = coalesce(escalated_at, clock_timestamp()), posted_paise = ?, posted_currency = ?, "
                + "provider_payment_id = coalesce(?, provider_payment_id), ledger_txn_id = ?, failure_code = NULL, "
                + "captured_at = coalesce(captured_at, clock_timestamp()), card_token = NULL, next_retry_at = NULL, "
                + "verify_due_at = NULL, lease_owner = NULL, lease_expires_at = NULL, version = version + 1 "
                + "WHERE payment_id = ? AND status = ? AND version = ?", postedPaise, postedCurrency,
                providerPaymentId, ledgerTxnId, w.paymentId(), w.status().name(), w.version()) == 1;
    }

    /** FLAG ESCALATE: records that the provider needs a human on this payment. No status change. */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean escalate(Decision decision, PaymentWork w, String reason) {
        if (decision.action() != Decision.Action.FLAG || decision.effect() != Decision.Effect.ESCALATE) {
            throw wrong(decision, "FLAG ESCALATE");
        }
        return jdbc.update("UPDATE payment SET escalated_at = coalesce(escalated_at, clock_timestamp()), "
                + "escalation_reason = coalesce(escalation_reason, ?), version = version + 1 "
                + "WHERE payment_id = ? AND version = ?", reason, w.paymentId(), w.version()) == 1;
    }

    /** QUARANTINE VERIFY_P10: a posted record with a different amount or currency is to be verified by query. */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean verifyDue(Decision decision, PaymentWork w) {
        if (decision.action() != Decision.Action.QUARANTINE || decision.effect() != Decision.Effect.VERIFY_P10) {
            throw wrong(decision, "QUARANTINE VERIFY_P10");
        }
        return jdbc.update("UPDATE payment SET verify_due_at = coalesce(verify_due_at, clock_timestamp()), "
                + "version = version + 1 WHERE payment_id = ? AND version = ?", w.paymentId(), w.version()) == 1;
    }

    // ---- mismatch verification (D15): the schedule only, no status is written here ----

    /** Claims payments whose verifying status query is due (SKIP LOCKED, committed at once; same lease as the worker). */
    public List<UUID> claimVerifyDue(String owner, Duration lease, int limit) {
        return leases.claim("payment", "payment_id", "verify_due_at <= clock_timestamp()", owner, lease, limit);
    }

    /** The verifying query could not decide: try again after {@code delay}. Only for the lease holder. */
    public void rescheduleVerify(UUID paymentId, String owner, Duration delay) {
        jdbc.update("UPDATE payment SET retry_count = retry_count + 1, "
                + "verify_due_at = clock_timestamp() + make_interval(secs => ?), lease_owner = NULL, "
                + "lease_expires_at = NULL WHERE payment_id = ? AND lease_owner = ?",
                delay.toMillis() / 1000.0, paymentId, owner);
    }

    /**
     * A payment where money may have moved needs a human and the machine has no move for it (another payment's
     * record, a posting that cannot be refunded, a verification that never got an answer): record it durably so
     * it can always be listed. The first reason wins; no status change. Also ends the verification.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void escalateManual(Decision decision, UUID paymentId, String reason) {
        if (decision.action() != Decision.Action.QUARANTINE) throw wrong(decision, "QUARANTINE");
        jdbc.update("UPDATE payment SET escalated_at = coalesce(escalated_at, clock_timestamp()), "
                + "escalation_reason = coalesce(escalation_reason, ?), verify_due_at = NULL, lease_owner = NULL, "
                + "lease_expires_at = NULL, version = version + 1 WHERE payment_id = ?", reason, paymentId);
    }

    /** Nothing more to verify (settled, mismatched, or left to manual action): stop the verification. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void clearVerify(UUID paymentId) {
        jdbc.update("UPDATE payment SET verify_due_at = NULL, lease_owner = NULL, lease_expires_at = NULL "
                + "WHERE payment_id = ?", paymentId);
    }

    private static IllegalStateException wrong(Decision decision, String expected) {
        return new IllegalStateException("expected " + expected + " but the machine said " + decision.action()
                + " " + decision.id() + " " + decision.effect());
    }
}
