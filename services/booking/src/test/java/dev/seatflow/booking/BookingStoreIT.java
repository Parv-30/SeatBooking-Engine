package dev.seatflow.booking;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.seatflow.booking.domain.BookingMachine;
import dev.seatflow.booking.domain.BookingStatus;
import dev.seatflow.booking.domain.Code;
import dev.seatflow.booking.domain.Code.Kind;
import dev.seatflow.booking.domain.Saga;
import dev.seatflow.booking.domain.Step;
import dev.seatflow.booking.domain.Trigger;
import dev.seatflow.booking.store.Booking;
import dev.seatflow.booking.store.BookingStore;
import dev.seatflow.booking.store.SagaStore;
import dev.seatflow.booking.testsupport.BookingStack;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** The schema (CHECKs, uniqueness, no card columns) and the two stores against a real Postgres, as the app role. */
@Testcontainers
class BookingStoreIT {

    private static final String SNAPSHOT = "[{\"minSeconds\":172800,\"inclusive\":false,\"percent\":90}]";

    @Container
    static final PostgreSQLContainer POSTGRES = BookingStack.postgres();

    private static ConfigurableApplicationContext app;
    private static JdbcTemplate jdbc;
    private static TransactionTemplate tx;
    private static BookingStore bookings;
    private static SagaStore sagas;

    @BeforeAll
    static void start() {
        app = BookingStack.start(POSTGRES);
        jdbc = app.getBean(JdbcTemplate.class);
        tx = new TransactionTemplate(app.getBean(PlatformTransactionManager.class));
        bookings = app.getBean(BookingStore.class);
        sagas = app.getBean(SagaStore.class);
    }

    @AfterAll
    static void stop() {
        app.close();
    }

    private static UUID insert(String status) {
        return insert(status, UUID.randomUUID().toString(), SNAPSHOT);
    }

    private static UUID insert(String status, String idempotencyKey, String snapshot) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO booking (booking_id, user_id, show_id, show_version, show_starts_at, venue_tz, "
                + "amount_paise, currency, hold_id, fencing_generation, fencing_counter, status, reserve_deadline, "
                + "refund_policy_snapshot, idempotency_key, request_hash, correlation_id, trace_id) "
                + "VALUES (?, 'u1', 'show-1', 1, now() + interval '3 days', 'Asia/Kolkata', 50000, 'INR', 'hold-1', 1, 7, "
                + "?, now() + interval '10 minutes', ?::jsonb, ?, repeat('a', 64), 'corr', 'trace')",
                id, status, snapshot, idempotencyKey);
        return id;
    }

    private static boolean inTx(java.util.function.BooleanSupplier work) {
        return Boolean.TRUE.equals(tx.execute(s -> work.getAsBoolean()));
    }

    private static Booking lockAndRead(UUID id) {
        return tx.execute(s -> bookings.lock(id).orElseThrow());
    }

    @Test
    void everyEnumStatusIsAcceptedAndAnythingElseRejectedByTheCheck() {
        for (BookingStatus status : BookingStatus.values()) {
            assertThat(insert(status.name())).isNotNull();
        }
        assertThatThrownBy(() -> insert("FAILED")).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> insert("confirmed")).isInstanceOf(DataIntegrityViolationException.class);
        assertThat(jdbc.queryForObject("SELECT count(DISTINCT status) FROM booking", Integer.class))
                .isGreaterThanOrEqualTo(BookingStatus.values().length);
    }

    @Test
    void amountsAreIntegerPaiseAndMustBePositive() {
        UUID id = insert("PENDING");
        assertThatThrownBy(() -> jdbc.update("UPDATE booking SET amount_paise = 0 WHERE booking_id = ?", id))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThat(jdbc.queryForObject("SELECT data_type FROM information_schema.columns WHERE table_schema = 'booking' "
                + "AND table_name = 'booking' AND column_name = 'amount_paise'", String.class)).isEqualTo("bigint");
        assertThat(jdbc.queryForObject("SELECT data_type FROM information_schema.columns WHERE table_schema = 'booking' "
                + "AND table_name = 'booking_seat' AND column_name = 'price_paise'", String.class)).isEqualTo("bigint");
    }

    @Test
    void thePolicySnapshotIsRequiredAndMustBeAFullSlabList() {
        assertThatThrownBy(() -> insert("PENDING", UUID.randomUUID().toString(), "[]"))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> insert("PENDING", UUID.randomUUID().toString(), "{\"version\":1}"))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void anIdempotencyKeyIsUniquePerUser() {
        UUID first = insert("PENDING", "key-dup", SNAPSHOT);
        assertThat(first).isNotNull();
        assertThatThrownBy(() -> insert("PENDING", "key-dup", SNAPSHOT))
                .isInstanceOf(DataIntegrityViolationException.class);
        jdbc.update("INSERT INTO booking (booking_id, user_id, show_id, show_version, show_starts_at, venue_tz, "
                + "amount_paise, currency, hold_id, fencing_generation, fencing_counter, status, reserve_deadline, "
                + "refund_policy_snapshot, idempotency_key, request_hash, correlation_id, trace_id) "
                + "VALUES (?, 'u2', 's', 1, now(), 'Asia/Kolkata', 1, 'INR', 'h', 1, 1, 'PENDING', now(), ?::jsonb, "
                + "'key-dup', repeat('b', 64), 'c', 't')", UUID.randomUUID(), SNAPSHOT);
    }

    @Test
    void noColumnCanHoldACardNumber() {
        List<String> columns = jdbc.queryForList("SELECT column_name FROM information_schema.columns "
                + "WHERE table_schema = 'booking' AND column_name ~* '(card|pan|cvv|cvc|expiry)'", String.class);
        assertThat(columns).containsExactly("card_token");
    }

    @Test
    void aMoveChangesStatusAndVersionOnlyForTheVersionItRead() {
        UUID id = insert("PENDING");
        Booking read = lockAndRead(id);
        assertThat(read.status()).isEqualTo(BookingStatus.PENDING);
        assertThat(read.version()).isZero();
        Code code = BookingMachine.decide(read.status(), Trigger.RESERVE_START, read.facts());
        assertThat(code).isEqualTo(Code.move(2));

        assertThat(inTx(() -> bookings.move(read, code, Map.of("status_reason", "starting")))).isTrue();
        Booking after = lockAndRead(id);
        assertThat(after.status()).isEqualTo(BookingStatus.RESERVING_SEATS);
        assertThat(after.version()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT status_reason FROM booking WHERE booking_id = ?", String.class, id))
                .isEqualTo("starting");

        // the same stale read again: another worker already won, nothing changes
        assertThat(inTx(() -> bookings.move(read, code, Map.of()))).isFalse();
        assertThat(lockAndRead(id).version()).isEqualTo(1);
    }

    @Test
    void aMoveFromTheWrongStateOrWithoutAMoveCodeIsRefusedBeforeAnySql() {
        UUID id = insert("CONFIRMED");
        Booking read = lockAndRead(id);
        assertThatThrownBy(() -> inTx(() -> bookings.move(read, Code.move(2), Map.of())))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> inTx(() -> bookings.move(read, Code.of(Kind.STALE), Map.of())))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(lockAndRead(id).status()).isEqualTo(BookingStatus.CONFIRMED);
    }

    @Test
    void aTransitionCannotWriteStatusOrAnyOtherColumnThroughTheColumnMap() {
        UUID id = insert("PENDING");
        Booking read = lockAndRead(id);
        Code code = Code.move(2);
        for (String column : List.of("status", "version", "booking_id", "amount_paise", "status_reason = 'x', status")) {
            assertThatThrownBy(() -> inTx(() -> bookings.move(read, code, Map.of(column, "CONFIRMED"))))
                    .as(column).isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(lockAndRead(id).status()).isEqualTo(BookingStatus.PENDING);
    }

    @Test
    void settledAtAndCancellationAreWrittenOnceAndTheRefundMirrorNeverLeavesSettled() {
        UUID id = insert("AWAITING_PAYMENT");
        Instant first = Instant.parse("2026-12-01T10:00:00Z");
        Booking read = lockAndRead(id);
        assertThat(inTx(() -> bookings.move(read, Code.move(6), Map.of(
                "payment_settled_at", first, "cancellation", "{\"slab\":90}", "refund_status", "SETTLED")))).isTrue();
        Booking second = lockAndRead(id);
        assertThat(second.status()).isEqualTo(BookingStatus.CONFIRMING_SEATS);
        assertThat(second.paymentSettledAt()).isEqualTo(first);
        assertThat(second.facts().paymentSettled()).isTrue();

        assertThat(inTx(() -> bookings.move(second, Code.move(14), Map.of(
                "payment_settled_at", Instant.parse("2026-12-02T10:00:00Z"), "cancellation", "{\"slab\":0}",
                "refund_status", "PENDING", "card_token", "tok")))).isTrue();
        Booking third = lockAndRead(id);
        assertThat(third.paymentSettledAt()).as("first value wins").isEqualTo(first);
        assertThat(jdbc.queryForObject("SELECT cancellation->>'slab' FROM booking WHERE booking_id = ?", String.class, id))
                .isEqualTo("90");
        assertThat(jdbc.queryForObject("SELECT refund_status FROM booking WHERE booking_id = ?", String.class, id))
                .as("a mirror never moves backwards from SETTLED").isEqualTo("SETTLED");

        assertThat(inTx(() -> bookings.move(third, Code.move(17), Map.of("card_token", (Object) "nulled")))).isTrue();
        Booking fourth = lockAndRead(id);
        assertThat(inTx(() -> bookings.move(fourth, Code.move(19), java.util.Collections.singletonMap("card_token", null))))
                .isTrue();
        assertThat(jdbc.queryForObject("SELECT card_token FROM booking WHERE booking_id = ?", String.class, id)).isNull();
    }

    @Test
    void lockRequiresATransaction() {
        assertThatThrownBy(() -> bookings.lock(UUID.randomUUID())).hasMessageContaining("transaction");
    }

    @Test
    void sagaStateFollowsScheduleRetryDoneAndStuck() {
        UUID id = insert("RESERVING_SEATS");
        Instant deadline = Instant.parse("2026-12-01T10:00:00Z");
        tx.executeWithoutResult(s -> sagas.schedule(id, Saga.CHECKOUT, Step.RESERVE_SEATS, null, deadline));
        assertThat(saga(id)).containsEntry("saga", "CHECKOUT").containsEntry("step", "RESERVE_SEATS")
                .containsEntry("status", "ACTIVE").containsEntry("retry_count", 0);

        assertThat(inTx(() -> sagas.retry(id, "SEAT_UNAVAILABLE", Duration.ofSeconds(30)))).isTrue();
        Map<String, Object> retried = saga(id);
        assertThat(retried).containsEntry("retry_count", 1).containsEntry("last_error_code", "SEAT_UNAVAILABLE");
        assertThat(jdbc.queryForObject("SELECT next_retry_at > clock_timestamp() + interval '20 seconds' "
                + "FROM saga_state WHERE booking_id = ?", Boolean.class, id)).isTrue();

        assertThat(inTx(() -> sagas.done(id, Step.START_PAYMENT))).as("not the active step").isFalse();
        assertThat(inTx(() -> sagas.done(id, Step.RESERVE_SEATS))).isTrue();
        assertThat(saga(id)).containsEntry("status", "DONE").containsEntry("last_ok_step", "RESERVE_SEATS");
        assertThat(inTx(() -> sagas.retry(id, "X", Duration.ZERO))).as("a finished step is not retried").isFalse();

        tx.executeWithoutResult(s -> sagas.schedule(id, Saga.CHECKOUT, Step.CONFIRM_SEATS, "payment_failed", null));
        assertThat(saga(id)).containsEntry("step", "CONFIRM_SEATS").containsEntry("status", "ACTIVE")
                .containsEntry("retry_count", 0).containsEntry("last_ok_step", "RESERVE_SEATS")
                .containsEntry("release_reason", "payment_failed");
        assertThat(inTx(() -> sagas.stuck(id, "RETRIES_EXHAUSTED"))).isTrue();
        assertThat(saga(id)).containsEntry("status", "STUCK").containsEntry("last_error_code", "RETRIES_EXHAUSTED");
        assertThat(inTx(() -> sagas.stuck(id, "AGAIN"))).isFalse();
    }

    @Test
    void sagaStateRejectsUnknownKindsAndNeedsABooking() {
        UUID id = insert("PENDING");
        assertThatThrownBy(() -> jdbc.update("INSERT INTO saga_state (booking_id, saga, step, status) "
                + "VALUES (?, 'OTHER', 'RESERVE_SEATS', 'ACTIVE')", id)).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update("INSERT INTO saga_state (booking_id, saga, step, status) "
                + "VALUES (?, 'CHECKOUT', 'RESERVE_SEATS', 'ACTIVE')", UUID.randomUUID()))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update("INSERT INTO saga_state (booking_id, saga, step, status, lease_owner) "
                + "VALUES (?, 'CHECKOUT', 'RESERVE_SEATS', 'ACTIVE', 'a')", id))
                .as("a lease needs an expiry").isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void ticketsAreUniquePerSeatAndTheSweeperIndexesExist() {
        UUID id = insert("CONFIRMED");
        jdbc.update("INSERT INTO ticket VALUES (?, ?, 'show-1', 'A1', 'UNUSED')", UUID.randomUUID(), id);
        assertThatThrownBy(() -> jdbc.update("INSERT INTO ticket VALUES (?, ?, 'show-1', 'A1', 'UNUSED')",
                UUID.randomUUID(), id)).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update("INSERT INTO ticket VALUES (?, ?, 'show-1', 'A2', 'USED')",
                UUID.randomUUID(), id)).isInstanceOf(DataIntegrityViolationException.class);
        assertThat(jdbc.queryForList("SELECT indexname FROM pg_indexes WHERE schemaname = 'booking'", String.class))
                .contains("booking_status_idx", "booking_reserve_deadline", "booking_reserved_until", "booking_pay_by",
                        "booking_unknown_since", "saga_due", "saga_lease", "saga_deadline");
    }

    private static Map<String, Object> saga(UUID id) {
        return jdbc.queryForMap("SELECT * FROM saga_state WHERE booking_id = ?", id);
    }
}
