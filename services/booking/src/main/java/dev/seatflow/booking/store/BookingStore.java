package dev.seatflow.booking.store;

import dev.seatflow.booking.domain.BookingMachine;
import dev.seatflow.booking.domain.BookingStatus;
import dev.seatflow.booking.domain.Code;
import dev.seatflow.booking.domain.Trigger;
import java.util.Set;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * The booking table. Status changes only here, in {@link #move}, from a machine {@link Code}, guarded by
 * {@code status} and {@code version} (optimistic locking, project-rules.md section 8).
 */
@Repository
public class BookingStore {

    private static final String COLUMNS = "booking_id, user_id, show_id, show_version, show_starts_at, status, version, "
            + "amount_paise, currency, hold_id, fencing_generation, fencing_counter, reserve_deadline, reserved_until, "
            + "pay_by, payment_requested_at, seat_flagged_at, payment_id, payment_settled_at, correlation_id, trace_id";

    /**
     * The columns a transition may set next to the status, each with its assignment. The first-wins ones keep the
     * first value ever written; the refund display mirror never moves backwards from SETTLED.
     */
    private static final Map<String, String> SETTABLE = Map.ofEntries(
            Map.entry("status_reason", "status_reason = ?"),
            Map.entry("reserved_until", "reserved_until = coalesce(reserved_until, ?)"),
            Map.entry("pay_by", "pay_by = coalesce(pay_by, ?)"),
            Map.entry("card_token", "card_token = ?"),
            Map.entry("payment_id", "payment_id = coalesce(payment_id, ?)"),
            Map.entry("payment_requested_at", "payment_requested_at = coalesce(payment_requested_at, ?)"),
            Map.entry("seat_flagged_at", "seat_flagged_at = coalesce(seat_flagged_at, ?)"),
            Map.entry("payment_settled_at", "payment_settled_at = coalesce(payment_settled_at, ?)"),
            Map.entry("cancellation", "cancellation = coalesce(cancellation, ?::jsonb)"),
            Map.entry("refund_status", "refund_status = CASE WHEN refund_status = 'SETTLED' THEN refund_status ELSE ? END"));

    private static final Set<String> REFUND_MIRROR = Set.of("REQUESTED", "PENDING", "UNKNOWN", "SETTLED", "FAILED_ESCALATED");

    private static final RowMapper<Booking> ROW = BookingStore::map;

    private final JdbcTemplate jdbc;

    public BookingStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }

    private static Booking map(ResultSet rs, int n) throws SQLException {
        return new Booking(rs.getObject("booking_id", UUID.class), rs.getString("user_id"), rs.getString("show_id"),
                rs.getLong("show_version"), instant(rs, "show_starts_at"), BookingStatus.valueOf(rs.getString("status")),
                rs.getLong("version"), rs.getLong("amount_paise"), rs.getString("currency"), rs.getString("hold_id"),
                rs.getLong("fencing_generation"), rs.getLong("fencing_counter"), instant(rs, "reserve_deadline"),
                instant(rs, "reserved_until"), instant(rs, "pay_by"), instant(rs, "payment_requested_at"),
                instant(rs, "seat_flagged_at"), rs.getObject("payment_id", UUID.class),
                instant(rs, "payment_settled_at"), rs.getString("correlation_id"), rs.getString("trace_id"));
    }

    /**
     * B1: inserts the booking in the state the machine's creation code leaves it in, with its seats and prices.
     * {@code reserve_deadline = now() + reserveWindow} is computed here once and never changes. A second insert with
     * the same {@code (user_id, idempotency_key)} fails with a unique violation (the caller answers it as a replay).
     *
     * @return the reserve deadline
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Instant create(NewBooking b, Code code, Duration reserveWindow) {
        if (!code.isMove() || code.transition() != BookingMachine.created().transition()) {
            throw new IllegalArgumentException("a booking is created only by B1, not by " + code);
        }
        BookingStatus initial = BookingMachine.target(code.transition());
        OffsetDateTime deadline = jdbc.queryForObject("INSERT INTO booking (booking_id, user_id, contact_name, "
                + "contact_email, show_id, show_version, show_starts_at, venue_tz, amount_paise, currency, hold_id, "
                + "fencing_generation, fencing_counter, status, reserve_deadline, refund_policy_snapshot, "
                + "refund_policy_id, refund_policy_version, idempotency_key, request_hash, correlation_id, trace_id, "
                + "movie_title, venue_name, screen_name) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, now() + ? * interval '1 millisecond', ?::jsonb, "
                + "?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING reserve_deadline", OffsetDateTime.class,
                b.bookingId(), b.userId(), b.contactName(), b.contactEmail(), b.showId(), b.showVersion(),
                OffsetDateTime.ofInstant(b.showStartsAt(), ZoneOffset.UTC), b.venueTz(), b.amountPaise(), b.currency(),
                b.holdId(), b.fencingGeneration(), b.fencingCounter(), initial.name(), reserveWindow.toMillis(),
                b.policySlabsJson(), b.policyId(), b.policyVersion(), b.idempotencyKey(), b.requestHash(),
                b.correlationId(), b.traceId(), b.movieTitle(), b.venueName(), b.screenName());
        jdbc.batchUpdate("INSERT INTO booking_seat (booking_id, seat_id, price_paise, tier) VALUES (?, ?, ?, ?)",
                b.seats(), b.seats().size(), (ps, seat) -> {
                    ps.setObject(1, b.bookingId());
                    ps.setString(2, seat.seatId());
                    ps.setLong(3, seat.pricePaise());
                    ps.setString(4, seat.tier());
                });
        return deadline.toInstant();
    }

    /** The booking this user's idempotency key made, if any. */
    public Optional<KeyedBooking> findByKey(String userId, String idempotencyKey) {
        return jdbc.query("SELECT booking_id, request_hash FROM booking WHERE user_id = ? AND idempotency_key = ?",
                (rs, n) -> new KeyedBooking(rs.getObject("booking_id", UUID.class), rs.getString("request_hash").trim()),
                userId, idempotencyKey).stream().findFirst();
    }

    /**
     * The keys of the {@code cancellation} document that the booking view reads for the refund amount and fee. The
     * cancel decision writes the document with exactly these names, from these constants.
     */
    public static final String CANCELLATION_REFUND_KEY = "refundPaise";
    public static final String CANCELLATION_FEE_KEY = "feePaise";

    private static String numberOf(String key, String alias) {
        return "CASE WHEN jsonb_typeof(cancellation->'" + key + "') = 'number' THEN (cancellation->>'" + key
                + "')::bigint END AS " + alias;
    }

    private static final String DETAIL = "SELECT booking_id, user_id, status, status_reason, show_id, show_starts_at, "
            + "amount_paise, currency, reserved_until, pay_by, refund_status, "
            + numberOf(CANCELLATION_REFUND_KEY, "refund_paise") + ", "
            + numberOf(CANCELLATION_FEE_KEY, "fee_paise")
            + ", payment_requested_at IS NOT NULL AS payment_requested, "
            + "EXISTS (SELECT 1 FROM cancelled_show c WHERE c.show_id = booking.show_id) AS show_cancelled FROM booking ";

    /** One booking for a read, with its seats (no row lock). */
    public Optional<BookingDetail> detail(UUID bookingId) {
        List<BookingDetail> found = jdbc.query(DETAIL + "WHERE booking_id = ?", (rs, n) -> detail(rs), bookingId);
        return withSeats(found).stream().findFirst();
    }

    /** The user's bookings, newest first, at most {@code limit}. */
    public List<BookingDetail> listByUser(String userId, int limit) {
        return withSeats(jdbc.query(DETAIL + "WHERE user_id = ? ORDER BY created_at DESC, booking_id LIMIT ?",
                (rs, n) -> detail(rs), userId, limit));
    }

    private static BookingDetail detail(ResultSet rs) throws SQLException {
        return new BookingDetail(rs.getObject("booking_id", UUID.class), rs.getString("user_id"),
                rs.getString("status"), rs.getString("status_reason"), rs.getString("show_id"),
                instant(rs, "show_starts_at"), List.of(), rs.getLong("amount_paise"), rs.getString("currency"),
                instant(rs, "reserved_until"), instant(rs, "pay_by"), rs.getString("refund_status"),
                (Long) rs.getObject("refund_paise"), (Long) rs.getObject("fee_paise"),
                rs.getBoolean("payment_requested"), rs.getBoolean("show_cancelled"));
    }

    private List<BookingDetail> withSeats(List<BookingDetail> details) {
        if (details.isEmpty()) {
            return details;
        }
        Map<UUID, List<SeatLine>> seats = new java.util.HashMap<>();
        String marks = String.join(", ", java.util.Collections.nCopies(details.size(), "?"));
        jdbc.query("SELECT booking_id, seat_id, tier, price_paise FROM booking_seat WHERE booking_id IN (" + marks
                + ") ORDER BY seat_id", (org.springframework.jdbc.core.RowCallbackHandler) rs ->
                        seats.computeIfAbsent(rs.getObject("booking_id", UUID.class), k -> new ArrayList<>())
                                .add(new SeatLine(rs.getString("seat_id"), rs.getString("tier"), rs.getLong("price_paise"))),
                details.stream().map(BookingDetail::bookingId).toArray());
        return details.stream().map(d -> new BookingDetail(d.bookingId(), d.userId(), d.status(), d.statusReason(),
                d.showId(), d.showStartsAt(), seats.getOrDefault(d.bookingId(), List.of()), d.amountPaise(),
                d.currency(), d.reservedUntil(), d.payBy(), d.refundStatus(), d.refundPaise(), d.feePaise(),
                d.paymentRequested(), d.showCancelled())).toList();
    }

    /** The customer's contact data and what the mail prints about the show, for the mail only (never logged). */
    public Optional<Contact> contact(UUID bookingId) {
        return jdbc.query("SELECT contact_name, contact_email, venue_tz, movie_title, venue_name, screen_name "
                + "FROM booking WHERE booking_id = ?",
                (rs, n) -> new Contact(rs.getString("contact_name"), rs.getString("contact_email"),
                        rs.getString("venue_tz"), rs.getString("movie_title"), rs.getString("venue_name"),
                        rs.getString("screen_name")), bookingId).stream().findFirst();
    }

    /** The booking's seat ids, sorted. */
    public List<String> seatIds(UUID bookingId) {
        return jdbc.queryForList("SELECT seat_id FROM booking_seat WHERE booking_id = ? ORDER BY seat_id",
                String.class, bookingId);
    }

    /** The ownership versions Seat gave this booking's seats (seats without one are left out). */
    public Map<String, Long> ownershipVersions(UUID bookingId) {
        Map<String, Long> versions = new TreeMap<>();
        jdbc.query("SELECT seat_id, ownership_version FROM booking_seat WHERE booking_id = ? "
                + "AND ownership_version IS NOT NULL", (org.springframework.jdbc.core.RowCallbackHandler) rs ->
                        versions.put(rs.getString("seat_id"), rs.getLong("ownership_version")), bookingId);
        return versions;
    }

    /**
     * Records the versions of seats that have none yet; a version already stored is never overwritten (a release
     * condition must not move). Seats the booking does not have are ignored.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void storeOwnershipVersions(UUID bookingId, Map<String, Long> versions) {
        for (Map.Entry<String, Long> version : new TreeMap<>(versions).entrySet()) {
            jdbc.update("UPDATE booking_seat SET ownership_version = ? WHERE booking_id = ? AND seat_id = ? "
                    + "AND ownership_version IS NULL", version.getValue(), bookingId, version.getKey());
        }
    }

    /** When the booking row last changed (a decision's time for the alert on a release that keeps failing), or null. */
    public Instant updatedAt(UUID bookingId) {
        return jdbc.query("SELECT updated_at FROM booking WHERE booking_id = ?", (rs, n) -> instant(rs, "updated_at"),
                bookingId).stream().findFirst().orElse(null);
    }

    /**
     * The opaque card token still waiting for Payment, if any. Not part of {@link Booking} on purpose: only the step
     * that hands it to Payment reads it.
     */
    public Optional<String> cardToken(UUID bookingId) {
        return jdbc.queryForList("SELECT card_token FROM booking WHERE booking_id = ? AND card_token IS NOT NULL",
                String.class, bookingId).stream().findFirst();
    }

    /**
     * Payment accepted the create: remember its id (the first one ever written stays) and forget the card token. No
     * status change.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void recordPaymentAccepted(UUID bookingId, UUID paymentId) {
        jdbc.update("UPDATE booking SET payment_id = coalesce(payment_id, ?), card_token = NULL, "
                + "version = version + 1, updated_at = now() WHERE booking_id = ?", paymentId, bookingId);
    }

    /** Forgets the card token of a booking that will not be charged with it any more. No status change. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void clearCardToken(UUID bookingId) {
        jdbc.update("UPDATE booking SET card_token = NULL, version = version + 1, updated_at = now() "
                + "WHERE booking_id = ? AND card_token IS NOT NULL", bookingId);
    }

    /** The database's clock: the one deadlines are compared with. */
    public Instant dbNow() {
        return jdbc.queryForObject("SELECT now()", OffsetDateTime.class).toInstant();
    }

    /** Reads and row-locks a booking for the rest of the transaction. */
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<Booking> lock(UUID bookingId) {
        return jdbc.query("SELECT " + COLUMNS + " FROM booking WHERE booking_id = ? FOR UPDATE", ROW, bookingId)
                .stream().findFirst();
    }

    /** Reads a booking without locking it (a read-only answer such as the cancellation quote). */
    public Optional<Booking> find(UUID bookingId) {
        return jdbc.query("SELECT " + COLUMNS + " FROM booking WHERE booking_id = ?", ROW, bookingId)
                .stream().findFirst();
    }

    /** The refund policy as it was when the booking was made; {@code slabsJson} is the full slab array. */
    public record PolicyTerms(UUID policyId, int version, String slabsJson) {
    }

    public Optional<PolicyTerms> policyTerms(UUID bookingId) {
        return jdbc.query("SELECT refund_policy_id, refund_policy_version, refund_policy_snapshot::text AS slabs "
                + "FROM booking WHERE booking_id = ?", (rs, n) -> new PolicyTerms(
                        rs.getObject("refund_policy_id", UUID.class), rs.getInt("refund_policy_version"),
                        rs.getString("slabs")), bookingId).stream().findFirst();
    }

    /** The cancel decision, if one was recorded. */
    public Optional<Cancellation> cancellation(UUID bookingId) {
        return jdbc.query("SELECT cancellation->>'trigger' AS cause, cancellation->>'idempotencyKey' AS request_key, "
                + "(cancellation->>'slabPercent')::int AS percent, "
                + "(cancellation->>'" + CANCELLATION_REFUND_KEY + "')::bigint AS refund_paise, "
                + "(cancellation->>'" + CANCELLATION_FEE_KEY + "')::bigint AS fee_paise, "
                + "cancellation->>'policyId' AS policy FROM booking WHERE booking_id = ? AND cancellation IS NOT NULL",
                (rs, n) -> new Cancellation(rs.getString("cause"), rs.getString("request_key"), rs.getInt("percent"),
                        rs.getLong("refund_paise"), rs.getLong("fee_paise"), rs.getString("policy")), bookingId)
                .stream().findFirst();
    }

    /**
     * Applies a MOVE {@code code} to the booking it was decided for:
     * {@code UPDATE ... WHERE booking_id = ? AND status = ? AND version = ?}. Answers false when another worker
     * changed the row first (re-read and re-decide). The code is decided again here for {@code trigger} against the
     * booking's own status and facts, so a code that was not decided for this exact row state is refused. {@code columns}
     * are extra columns of the same row, by name; a name outside the allow-list is rejected, so no caller can write
     * status through it.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean move(Booking booking, Trigger trigger, Code code, Map<String, Object> columns) {
        BookingStatus to = checkedTarget(booking, trigger, code);
        List<Object> extra = new ArrayList<>();
        String assignments = assignments(columns, extra);
        List<Object> args = new ArrayList<>();
        args.add(to.name());
        args.addAll(extra);
        args.add(booking.bookingId());
        args.add(booking.status().name());
        args.add(booking.version());
        int rows = jdbc.update("UPDATE booking SET status = ?, version = version + 1, updated_at = now()"
                + assignments + " WHERE booking_id = ? AND status = ? AND version = ?", args.toArray());
        return rows == 1;
    }

    /**
     * RFC 5.1: a settlement or mismatch that is stale in CM, RP or RD still records {@code payment_settled_at} once, so
     * a late PaymentFailed cannot take B21. No status change, but the version moves: a booking read before this mark
     * then loses its {@link #move}, so a decision taken on "not settled" can never be applied over a settlement.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean markPaymentSettled(UUID bookingId, Instant at) {
        return jdbc.update("UPDATE booking SET payment_settled_at = ?, version = version + 1, updated_at = now() "
                + "WHERE booking_id = ? AND payment_settled_at IS NULL",
                OffsetDateTime.ofInstant(at, ZoneOffset.UTC), bookingId) == 1;
    }

    /** Remembers that Seat was told to keep the seats; true only the first time. No status change. */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean flagSeats(UUID bookingId, Instant at) {
        return jdbc.update("UPDATE booking SET seat_flagged_at = ?, version = version + 1, updated_at = now() "
                + "WHERE booking_id = ? AND seat_flagged_at IS NULL",
                OffsetDateTime.ofInstant(at, ZoneOffset.UTC), bookingId) == 1;
    }

    /**
     * The refund display mirror alone (a MIRROR cell), which never moves backwards from SETTLED. No status change, and
     * {@code updated_at} stays: it times how long a booking has waited in its state.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void mirrorRefund(UUID bookingId, String refund) {
        if (refund == null || !REFUND_MIRROR.contains(refund)) {
            throw new IllegalArgumentException("refund mirror must be one of " + REFUND_MIRROR + ", not " + refund);
        }
        jdbc.update("UPDATE booking SET refund_status = ? WHERE booking_id = ? "
                + "AND refund_status IS DISTINCT FROM 'SETTLED'", refund, bookingId);
    }

    /** The ids the booking was created with, for work that has no request of its own. */
    public record Origin(String correlationId, String traceId) {
    }

    public Optional<Origin> origin(UUID bookingId) {
        return jdbc.query("SELECT correlation_id, trace_id FROM booking WHERE booking_id = ?",
                (rs, n) -> new Origin(rs.getString("correlation_id"), rs.getString("trace_id")), bookingId)
                .stream().findFirst();
    }

    /** The target of {@code code}: a MOVE that is exactly what the machine decides for this booking and trigger. */
    private static BookingStatus checkedTarget(Booking booking, Trigger trigger, Code code) {
        if (!code.isMove()) {
            throw new IllegalArgumentException("only a MOVE changes the status, not " + code.kind());
        }
        Code decided = BookingMachine.decide(booking.status(), trigger, booking.facts());
        if (!decided.equals(code)) {
            throw new IllegalStateException(code + " is not what " + trigger + " decides in " + booking.status()
                    + " (" + decided + ")");
        }
        return BookingMachine.target(code.transition());
    }

    private static String assignments(Map<String, Object> columns, List<Object> values) {
        StringBuilder sql = new StringBuilder();
        for (Map.Entry<String, Object> column : new TreeMap<>(columns == null ? Map.<String, Object>of() : columns).entrySet()) {
            String assignment = SETTABLE.get(column.getKey());
            if (assignment == null) {
                throw new IllegalArgumentException("column not settable by a transition: " + column.getKey());
            }
            sql.append(", ").append(assignment);
            Object value = column.getValue();
            if (column.getKey().equals("refund_status") && (value == null || !REFUND_MIRROR.contains(value))) {
                throw new IllegalArgumentException("refund_status must be one of " + REFUND_MIRROR + ", not " + value);
            }
            values.add(value instanceof Instant at ? OffsetDateTime.ofInstant(at, ZoneOffset.UTC) : value);
        }
        return sql.toString();
    }
}
