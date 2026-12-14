package dev.seatflow.booking;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.seatflow.booking.domain.BookingMachine;
import dev.seatflow.booking.domain.BookingStatus;
import dev.seatflow.booking.domain.Code;
import dev.seatflow.booking.domain.Code.Kind;
import dev.seatflow.booking.domain.Facts;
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
                + "refund_policy_snapshot, idempotency_key, request_hash, correlation_id, trace_id, "
                + "payment_settled_at, cancellation) "
                + "VALUES (?, 'u1', 'show-1', 1, now() + interval '3 days', 'Asia/Kolkata', 50000, 'INR', 'hold-1', 1, 7, "
                + "?, now() + interval '10 minutes', ?::jsonb, ?, repeat('a', 64), 'corr', 'trace', "
                + "CASE WHEN ? THEN now() END, CASE WHEN ? THEN '{\"slab\":90}'::jsonb END)",
                id, status, snapshot, idempotencyKey,
                List.of("CONFIRMING_SEATS", "CONFIRMED").contains(status),
                List.of("CANCELLATION_PENDING", "CANCELLED").contains(status));
        return id;
    }

    /** Lock, decide for the trigger, and move, in one transaction; the way a worker uses the stores. */
    private static boolean fire(UUID id, Trigger trigger, Map<String, Object> columns) {
        return inTx(() -> {
            Booking b = bookings.lock(id).orElseThrow();
            Code code = BookingMachine.decide(b.status(), trigger, b.facts());
            return code.isMove() && bookings.move(b, trigger, code, columns);
        });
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
        assertThat(code.transition()).isEqualTo(2);

        assertThat(inTx(() -> bookings.move(read, Trigger.RESERVE_START, code, Map.of("status_reason", "starting"))))
                .isTrue();
        Booking after = lockAndRead(id);
        assertThat(after.status()).isEqualTo(BookingStatus.RESERVING_SEATS);
        assertThat(after.version()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT status_reason FROM booking WHERE booking_id = ?", String.class, id))
                .isEqualTo("starting");

        // the same stale read again: another worker already won, nothing changes
        assertThat(inTx(() -> bookings.move(read, Trigger.RESERVE_START, code, Map.of()))).isFalse();
        assertThat(lockAndRead(id).version()).isEqualTo(1);
    }

    @Test
    void aMoveThatTheMachineDidNotDecideForThisRowIsRefusedBeforeAnySql() {
        UUID confirmed = insert("CONFIRMED");
        Booking read = lockAndRead(confirmed);
        // a genuine code, but decided for another state or another trigger
        Code forOtherState = BookingMachine.decide(BookingStatus.PENDING, Trigger.RESERVE_START, read.facts());
        assertThatThrownBy(() -> inTx(() -> bookings.move(read, Trigger.RESERVE_START, forOtherState, Map.of())))
                .isInstanceOf(IllegalStateException.class);
        Code cancel = BookingMachine.decide(BookingStatus.CONFIRMED, Trigger.CUSTOMER_CANCEL, read.facts());
        assertThatThrownBy(() -> inTx(() -> bookings.move(read, Trigger.RESERVE_START, cancel, Map.of())))
                .as("right code, wrong trigger").isInstanceOf(IllegalStateException.class);
        Code stale = BookingMachine.decide(BookingStatus.CONFIRMED, Trigger.RESERVE_START, read.facts());
        assertThatThrownBy(() -> inTx(() -> bookings.move(read, Trigger.RESERVE_START, stale, Map.of())))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(lockAndRead(confirmed).status()).isEqualTo(BookingStatus.CONFIRMED);

        // stale facts: B9 decided while no payment was requested is refused once the row says one was
        UUID ap = insert("AWAITING_PAYMENT");
        Booking before = lockAndRead(ap);
        Code expire = BookingMachine.decide(before.status(), Trigger.UNPAID_EXPIRY, before.facts());
        assertThat(expire.transition()).isEqualTo(9);
        jdbc.update("UPDATE booking SET payment_requested_at = now() WHERE booking_id = ?", ap);
        Booking now = lockAndRead(ap);
        assertThatThrownBy(() -> inTx(() -> bookings.move(now, Trigger.UNPAID_EXPIRY, expire, Map.of())))
                .isInstanceOf(IllegalStateException.class);
        assertThat(fire(ap, Trigger.UNPAID_EXPIRY, Map.of())).as("decide says stale: no move code").isFalse();
    }

    @Test
    void aTransitionCannotWriteStatusOrAnyOtherColumnThroughTheColumnMap() {
        UUID id = insert("PENDING");
        Booking read = lockAndRead(id);
        Code code = BookingMachine.decide(read.status(), Trigger.RESERVE_START, read.facts());
        for (String column : List.of("status", "version", "booking_id", "amount_paise", "status_reason = 'x', status")) {
            assertThatThrownBy(() -> inTx(() -> bookings.move(read, Trigger.RESERVE_START, code,
                    Map.of(column, "CONFIRMED")))).as(column).isInstanceOf(IllegalArgumentException.class);
        }
        for (Object bad : new Object[] {"DONE", ""}) {
            assertThatThrownBy(() -> inTx(() -> bookings.move(read, Trigger.RESERVE_START, code,
                    Map.of("refund_status", bad)))).as("refund_status " + bad).isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> inTx(() -> bookings.move(read, Trigger.RESERVE_START, code,
                java.util.Collections.singletonMap("refund_status", null)))).isInstanceOf(IllegalArgumentException.class);
        assertThat(lockAndRead(id).status()).isEqualTo(BookingStatus.PENDING);
    }

    @Test
    void firstWritesWinAndTheRefundMirrorNeverLeavesSettled() {
        UUID id = insert("AWAITING_PAYMENT");
        Instant first = Instant.parse("2026-12-01T10:00:00Z");
        Instant until = Instant.parse("2026-12-01T10:10:00Z");
        assertThat(fire(id, Trigger.SETTLED_MATCH, Map.of("payment_settled_at", first, "cancellation", "{\"slab\":90}",
                "refund_status", "SETTLED", "reserved_until", until, "pay_by", until))).isTrue();
        Booking second = lockAndRead(id);
        assertThat(second.status()).isEqualTo(BookingStatus.CONFIRMING_SEATS);
        assertThat(second.paymentSettledAt()).isEqualTo(first);
        assertThat(second.facts().paymentSettled()).isTrue();

        assertThat(fire(id, Trigger.CONFIRM_OK, Map.of("payment_settled_at", Instant.parse("2026-12-02T10:00:00Z"),
                "cancellation", "{\"slab\":0}", "refund_status", "PENDING", "card_token", "tok",
                "reserved_until", Instant.parse("2026-12-05T00:00:00Z"), "pay_by", Instant.parse("2026-12-05T00:00:00Z"))))
                .isTrue();
        Booking third = lockAndRead(id);
        assertThat(third.paymentSettledAt()).as("first value wins").isEqualTo(first);
        assertThat(third.reservedUntil()).as("the seat deadline is written once").isEqualTo(until);
        assertThat(third.payBy()).as("pay_by is written once").isEqualTo(until);
        assertThat(jdbc.queryForObject("SELECT cancellation->>'slab' FROM booking WHERE booking_id = ?", String.class, id))
                .isEqualTo("90");
        assertThat(jdbc.queryForObject("SELECT refund_status FROM booking WHERE booking_id = ?", String.class, id))
                .as("a mirror never moves backwards from SETTLED").isEqualTo("SETTLED");

        assertThat(fire(id, Trigger.CUSTOMER_CANCEL, Map.of("card_token", "nulled"))).isTrue();
        assertThat(fire(id, Trigger.RELEASED, java.util.Collections.singletonMap("card_token", null))).isTrue();
        assertThat(lockAndRead(id).status()).isEqualTo(BookingStatus.CANCELLED);
        assertThat(jdbc.queryForObject("SELECT card_token FROM booking WHERE booking_id = ?", String.class, id)).isNull();
    }

    @Test
    void theDatabaseRefusesConfirmationWithoutSettlementAndCancellationWithoutDecisionData() {
        UUID ap = insert("AWAITING_PAYMENT");
        // B6 without payment_settled_at (a buggy caller): the CHECK stops it
        assertThatThrownBy(() -> fire(ap, Trigger.SETTLED_MATCH, Map.of())).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update("UPDATE booking SET status = 'CONFIRMED' WHERE booking_id = ?", ap))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThat(lockAndRead(ap).status()).isEqualTo(BookingStatus.AWAITING_PAYMENT);

        UUID co = insert("CONFIRMED");
        assertThatThrownBy(() -> fire(co, Trigger.CUSTOMER_CANCEL, Map.of())).isInstanceOf(DataIntegrityViolationException.class);
        assertThat(lockAndRead(co).status()).isEqualTo(BookingStatus.CONFIRMED);
    }

    @Test
    void aLateSettlementInCompensatingStillRecordsTheSettleTimeSoALateFailureCannotTakeB21() {
        UUID id = insert("COMPENSATING");
        assertThat(lockAndRead(id).facts().paymentSettled()).isFalse();
        assertThat(BookingMachine.decide(BookingStatus.COMPENSATING, Trigger.SETTLED_MATCH, lockAndRead(id).facts()).kind())
                .isEqualTo(Kind.STALE);
        Instant at = Instant.parse("2026-12-01T10:00:00Z");
        assertThat(inTx(() -> bookings.markPaymentSettled(id, at))).isTrue();
        assertThat(inTx(() -> bookings.markPaymentSettled(id, Instant.parse("2026-12-03T10:00:00Z")))).as("once").isFalse();
        Booking b = lockAndRead(id);
        assertThat(b.paymentSettledAt()).isEqualTo(at);
        assertThat(b.status()).as("not a status move").isEqualTo(BookingStatus.COMPENSATING);
        assertThat(b.version()).as("a booking read before the mark loses its move").isEqualTo(1);
        assertThat(BookingMachine.decide(b.status(), Trigger.PAYMENT_FAILED, b.facts()).kind()).isEqualTo(Kind.STALE);
        assertThat(fire(id, Trigger.PAYMENT_FAILED, Map.of())).isFalse();
    }

    /** R-1: a booking read before a concurrent settlement mark can never take B21 over a settled payment. */
    @Test
    void aBookingReadBeforeTheSettlementMarkCannotTakeB21() {
        UUID id = insert("COMPENSATING");
        Booking before = lockAndRead(id);
        Code b21 = BookingMachine.decide(before.status(), Trigger.PAYMENT_FAILED, before.facts());
        assertThat(b21.transition()).isEqualTo(21);

        assertThat(inTx(() -> bookings.markPaymentSettled(id, Instant.now()))).isTrue();

        assertThat(inTx(() -> bookings.move(before, Trigger.PAYMENT_FAILED, b21, Map.of()))).isFalse();
        assertThat(lockAndRead(id).status()).isEqualTo(BookingStatus.COMPENSATING);
    }

    @Test
    void lockRequiresATransaction() {
        assertThatThrownBy(() -> bookings.lock(UUID.randomUUID())).hasMessageContaining("transaction");
    }

    private static final String W1 = "worker-1";

    @Test
    void sagaStateFollowsScheduleRetryDoneAndStuck() {
        UUID id = insert("RESERVING_SEATS");
        Instant deadline = Instant.parse("2026-12-01T10:00:00Z");
        tx.executeWithoutResult(s -> sagas.schedule(id, Saga.CHECKOUT, Step.RESERVE_SEATS, null, deadline));
        assertThat(saga(id)).containsEntry("saga", "CHECKOUT").containsEntry("step", "RESERVE_SEATS")
                .containsEntry("status", "ACTIVE").containsEntry("retry_count", 0);

        assertThat(inTx(() -> sagas.retry(id, Step.RESERVE_SEATS, W1, "SEAT_UNAVAILABLE", Duration.ofSeconds(30)))).isTrue();
        assertThat(saga(id)).containsEntry("retry_count", 1).containsEntry("last_error_code", "SEAT_UNAVAILABLE");
        assertThat(jdbc.queryForObject("SELECT next_retry_at > clock_timestamp() + interval '20 seconds' "
                + "FROM saga_state WHERE booking_id = ?", Boolean.class, id)).isTrue();

        assertThat(inTx(() -> sagas.done(id, Step.START_PAYMENT, W1))).as("not the active step").isFalse();
        assertThat(inTx(() -> sagas.done(id, Step.RESERVE_SEATS, W1))).isTrue();
        assertThat(saga(id)).containsEntry("status", "DONE").containsEntry("last_ok_step", "RESERVE_SEATS");
        assertThat(inTx(() -> sagas.retry(id, Step.RESERVE_SEATS, W1, "X", Duration.ZERO)))
                .as("a finished step is not retried").isFalse();

        tx.executeWithoutResult(s -> sagas.schedule(id, Saga.CHECKOUT, Step.CONFIRM_SEATS, "payment_failed", null));
        assertThat(saga(id)).containsEntry("step", "CONFIRM_SEATS").containsEntry("status", "ACTIVE")
                .containsEntry("retry_count", 0).containsEntry("last_ok_step", "RESERVE_SEATS")
                .containsEntry("release_reason", "payment_failed");
        assertThat(inTx(() -> sagas.stuck(id, Step.CONFIRM_SEATS, W1, "RETRIES_EXHAUSTED"))).isTrue();
        assertThat(saga(id)).containsEntry("status", "STUCK").containsEntry("last_error_code", "RETRIES_EXHAUSTED");
        assertThat(inTx(() -> sagas.stuck(id, Step.CONFIRM_SEATS, W1, "AGAIN"))).isFalse();
    }

    @Test
    void aStaleWorkerCannotTouchANewlyScheduledStepOrAStepAnotherWorkerLeased() {
        UUID id = insert("AWAITING_PAYMENT");
        jdbc.update("DELETE FROM saga_state WHERE booking_id <> ?", id);
        tx.executeWithoutResult(s -> sagas.schedule(id, Saga.CHECKOUT, Step.START_PAYMENT, null, null));
        tx.executeWithoutResult(s -> sagas.schedule(id, Saga.CHECKOUT, Step.CONFIRM_SEATS, null, null));
        Map<String, Object> before = saga(id);
        assertThat(inTx(() -> sagas.retry(id, Step.START_PAYMENT, W1, "LATE", Duration.ofSeconds(60)))).isFalse();
        assertThat(inTx(() -> sagas.stuck(id, Step.START_PAYMENT, W1, "LATE"))).isFalse();
        assertThat(inTx(() -> sagas.done(id, Step.START_PAYMENT, W1))).isFalse();
        assertThat(saga(id)).isEqualTo(before);

        // another worker holds the lease on the current step
        assertThat(sagas.claimDue("worker-2", Duration.ofMinutes(5), 10).stream().map(SagaStore.Claimed::bookingId))
                .contains(id);
        assertThat(inTx(() -> sagas.retry(id, Step.CONFIRM_SEATS, W1, "LATE", Duration.ofSeconds(60)))).isFalse();
        assertThat(inTx(() -> sagas.stuck(id, Step.CONFIRM_SEATS, W1, "LATE"))).isFalse();
        assertThat(inTx(() -> sagas.retry(id, Step.CONFIRM_SEATS, "worker-2", "OK", Duration.ofSeconds(60)))).isTrue();
    }

    @Test
    void claimDueLeasesEachDueStepToExactlyOneWorkerUnderConcurrency() throws Exception {
        jdbc.update("DELETE FROM saga_state");
        int total = 40;
        List<UUID> ids = new java.util.ArrayList<>();
        for (int i = 0; i < total; i++) {
            UUID id = insert("RESERVING_SEATS");
            ids.add(id);
            tx.executeWithoutResult(s -> sagas.schedule(id, Saga.CHECKOUT, Step.RESERVE_SEATS, null, null));
        }
        // not due yet, and one with a live lease: never claimed
        UUID later = insert("RESERVING_SEATS");
        tx.executeWithoutResult(s -> sagas.schedule(later, Saga.CHECKOUT, Step.RESERVE_SEATS, null, null));
        jdbc.update("UPDATE saga_state SET next_retry_at = now() + interval '1 hour' WHERE booking_id = ?", later);

        int workers = 8;
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(workers);
        java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
        List<java.util.concurrent.Future<List<UUID>>> results = new java.util.ArrayList<>();
        for (int w = 0; w < workers; w++) {
            String owner = "claimer-" + w;
            results.add(pool.submit(() -> {
                go.await();
                List<UUID> mine = new java.util.ArrayList<>();
                List<SagaStore.Claimed> got;
                do {
                    got = sagas.claimDue(owner, Duration.ofMinutes(5), 3);
                    got.forEach(c -> mine.add(c.bookingId()));
                } while (!got.isEmpty());
                return mine;
            }));
        }
        go.countDown();
        List<UUID> all = new java.util.ArrayList<>();
        for (var f : results) {
            all.addAll(f.get(60, java.util.concurrent.TimeUnit.SECONDS));
        }
        pool.shutdownNow();
        assertThat(all).as("no step claimed twice").doesNotHaveDuplicates().containsExactlyInAnyOrderElementsOf(ids);
        assertThat(all).doesNotContain(later);
        assertThat(jdbc.queryForObject("SELECT count(DISTINCT lease_owner) FROM saga_state WHERE lease_owner IS NOT NULL",
                Integer.class)).isGreaterThan(1);

        // an expired lease is claimable again
        jdbc.update("UPDATE saga_state SET lease_expires_at = now() - interval '1 second' WHERE booking_id = ?", ids.get(0));
        assertThat(sagas.claimDue("rescuer", Duration.ofMinutes(5), 10)).extracting(SagaStore.Claimed::bookingId)
                .containsExactly(ids.get(0));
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

    @Test
    void createTakesOnlyTheCreationCodeAndNeverAnotherTransitionOrAStaleCell() {
        var newBooking = new dev.seatflow.booking.store.NewBooking(UUID.randomUUID(), "u-create", null, null, "show-1", 1,
                Instant.now().plus(Duration.ofDays(3)), "Asia/Kolkata", 100, "INR", "hold-1", 1, 1, SNAPSHOT,
                UUID.randomUUID(), 1, UUID.randomUUID().toString(), "a".repeat(64), "corr", "trace",
                List.of(new dev.seatflow.booking.store.SeatLine("A1", "GOLD", 100)), null, null, null);
        Code reserve = BookingMachine.decide(BookingStatus.PENDING, Trigger.RESERVE_START, Facts.NONE);   // B2
        Code stale = BookingMachine.decide(BookingStatus.CONFIRMED, Trigger.RESERVE_START, Facts.NONE);
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> bookings.create(newBooking, reserve, Duration.ofMinutes(10))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> bookings.create(newBooking, stale, Duration.ofMinutes(10))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM booking WHERE booking_id = ?", Long.class,
                newBooking.bookingId())).isZero();
        tx.executeWithoutResult(s -> bookings.create(newBooking, BookingMachine.created(), Duration.ofMinutes(10)));
        assertThat(jdbc.queryForObject("SELECT status FROM booking WHERE booking_id = ?", String.class,
                newBooking.bookingId())).isEqualTo("PENDING");
    }

    @Test
    void theViewReadsTheRefundAmountsUnderTheSharedCancellationKeys() {
        UUID id = insert("CANCELLED");
        jdbc.update("UPDATE booking SET refund_status = 'PENDING', cancellation = ?::jsonb WHERE booking_id = ?",
                "{\"" + BookingStore.CANCELLATION_REFUND_KEY + "\":45000,\"" + BookingStore.CANCELLATION_FEE_KEY
                        + "\":5000,\"slab\":90}", id);
        var detail = bookings.detail(id).orElseThrow();
        assertThat(detail.refundPaise()).isEqualTo(45000L);
        assertThat(detail.feePaise()).isEqualTo(5000L);
        assertThat(detail.refundStatus()).isEqualTo("PENDING");

        // a document without the keys (any other spelling) shows no amounts rather than wrong ones
        UUID other = insert("CANCELLED");
        jdbc.update("UPDATE booking SET refund_status = 'PENDING', cancellation = '{\"refund\":1,\"fee\":2}'::jsonb "
                + "WHERE booking_id = ?", other);
        assertThat(bookings.detail(other).orElseThrow().refundPaise()).isNull();
        assertThat(BookingStore.CANCELLATION_REFUND_KEY).isEqualTo("refundPaise");
        assertThat(BookingStore.CANCELLATION_FEE_KEY).isEqualTo("feePaise");
    }
}
