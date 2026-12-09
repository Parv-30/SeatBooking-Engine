package dev.seatflow.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.seatflow.payment.app.BookingEventConsumer;
import dev.seatflow.payment.app.CreatePayment;
import dev.seatflow.payment.app.PaymentCreator;
import dev.seatflow.payment.testsupport.PaymentStack;
import dev.seatflow.platform.admin.ApiException;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

class BookingFlagIT {

    private static ConfigurableApplicationContext app;
    private static JdbcTemplate jdbc;
    private static PaymentCreator creator;
    private static BookingEventConsumer consumer;

    @BeforeAll
    static void start() {
        app = PaymentStack.start();
        jdbc = app.getBean(JdbcTemplate.class);
        creator = app.getBean(PaymentCreator.class);
        consumer = app.getBean(BookingEventConsumer.class);
    }

    @AfterAll
    static void stop() {
        app.close();
    }

    private static CreatePayment request(UUID booking) {
        return new CreatePayment(booking, "u", 1000, "INR", "tok", Instant.now().plusSeconds(600));
    }

    private static void compensating(UUID booking, UUID eventId) {
        consumer.on(PaymentStack.bookingEvent("BookingCompensating", eventId, booking,
                "{\"bookingId\":\"" + booking + "\",\"showId\":\"s1\",\"reason\":\"SEAT_LOST\",\"amountPaise\":1000,"
                        + "\"currency\":\"INR\"}"));
    }

    private static void ended(String type, UUID booking, UUID eventId) {
        consumer.on(PaymentStack.bookingEvent(type, eventId, booking,
                "{\"bookingId\":\"" + booking + "\",\"showId\":\"s1\",\"reason\":\"TIMEOUT\"}"));
    }

    private static int failedEvents(UUID booking, String code) {
        return jdbc.queryForObject("SELECT count(*) FROM outbox WHERE body->>'type' = 'PaymentFailed' "
                + "AND body->'payload'->>'bookingId' = ? AND body->'payload'->>'failureCode' = ?",
                Integer.class, booking.toString(), code);
    }

    private static String status(UUID booking) {
        return jdbc.queryForObject("SELECT status FROM payment WHERE booking_id = ?", String.class, booking);
    }

    @Test
    void noLateCharge() {
        UUID booking = UUID.randomUUID();
        compensating(booking, UUID.randomUUID());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM booking_flag WHERE booking_id = ?", Integer.class,
                booking)).isEqualTo(1);
        assertThat(failedEvents(booking, "NO_PAYMENT")).isEqualTo(1);
        UUID flagged = jdbc.queryForObject("SELECT payment_id FROM booking_flag WHERE booking_id = ?", UUID.class,
                booking);
        assertThat(jdbc.queryForObject("SELECT aggregate_id FROM outbox WHERE body->>'type' = 'PaymentFailed' "
                + "AND body->'payload'->>'bookingId' = ?", String.class, booking.toString()))
                .isEqualTo(flagged.toString());

        assertThatThrownBy(() -> creator.create(request(booking)))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.status()).isEqualTo(409);
                    assertThat(e.code()).isEqualTo("BOOKING_CLOSED");
                });
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment WHERE booking_id = ?", Integer.class, booking))
                .isZero();
    }

    @Test
    void aReissuedCompensatingIsAnsweredAgainButARedeliveryIsNot() {
        UUID booking = UUID.randomUUID();
        UUID first = UUID.randomUUID();
        compensating(booking, first);
        compensating(booking, first);                       // redelivery: inbox dedupe
        assertThat(failedEvents(booking, "NO_PAYMENT")).isEqualTo(1);
        compensating(booking, UUID.randomUUID());           // re-issued: new eventId
        assertThat(failedEvents(booking, "NO_PAYMENT")).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT count(DISTINCT aggregate_id) FROM outbox WHERE "
                + "body->'payload'->>'bookingId' = ?", Integer.class, booking.toString())).isEqualTo(1);
    }

    @Test
    void expiredAndFailedOnlyWriteTheFlag() {
        for (String type : new String[] {"BookingExpired", "BookingFailed"}) {
            UUID booking = UUID.randomUUID();
            ended(type, booking, UUID.randomUUID());
            assertThat(jdbc.queryForObject("SELECT reason FROM booking_flag WHERE booking_id = ?", String.class,
                    booking)).isEqualTo("TIMEOUT");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox WHERE body->'payload'->>'bookingId' = ?",
                    Integer.class, booking.toString())).isZero();
            assertThatThrownBy(() -> creator.create(request(booking))).isInstanceOf(ApiException.class);
        }
    }

    @Test
    void theGridIsAppliedToAnExistingPayment() {
        // INITIATED: P8, one PaymentFailed, card token dropped
        UUID initiated = UUID.randomUUID();
        creator.create(request(initiated));
        compensating(initiated, UUID.randomUUID());
        assertThat(status(initiated)).isEqualTo("FAILED");
        assertThat(jdbc.queryForObject("SELECT card_token FROM payment WHERE booking_id = ?", String.class,
                initiated)).isNull();
        assertThat(failedEvents(initiated, "BOOKING_CLOSED")).isEqualTo(1);
        assertThat(failedEvents(initiated, "NO_PAYMENT")).isZero();
        assertThat(jdbc.queryForObject("SELECT payment_id FROM booking_flag WHERE booking_id = ?", UUID.class,
                initiated)).isEqualTo(jdbc.queryForObject("SELECT payment_id FROM payment WHERE booking_id = ?",
                UUID.class, initiated));
        compensating(initiated, UUID.randomUUID());          // FAILED: nothing more
        assertThat(failedEvents(initiated, "BOOKING_CLOSED")).isEqualTo(1);

        // in-flight: refund_on_settle, status kept; UNKNOWN is also made due now
        for (String state : new String[] {"CAPTURE_PENDING", "UNKNOWN", "CAPTURED"}) {
            for (String type : new String[] {"BookingCompensating", "BookingExpired"}) {
                UUID booking = UUID.randomUUID();
                creator.create(request(booking));
                jdbc.update("UPDATE payment SET status = ?, next_retry_at = now() + interval '1 hour' "
                        + "WHERE booking_id = ?", state, booking);
                if (type.equals("BookingCompensating")) {
                    compensating(booking, UUID.randomUUID());
                } else {
                    ended(type, booking, UUID.randomUUID());
                }
                assertThat(status(booking)).isEqualTo(state);
                assertThat(jdbc.queryForObject("SELECT refund_on_settle FROM payment WHERE booking_id = ?",
                        Boolean.class, booking)).as(state + type).isTrue();
                assertThat(jdbc.queryForObject("SELECT next_retry_at <= now() FROM payment WHERE booking_id = ?",
                        Boolean.class, booking)).as(state + type).isEqualTo(state.equals("UNKNOWN"));
                assertThat(failedEvents(booking, "BOOKING_CLOSED")).isZero();
            }
        }
    }

    @Test
    void aRedeliveredEventChangesNothingTheSecondTime() {
        UUID booking = UUID.randomUUID();
        creator.create(request(booking));
        UUID eventId = UUID.randomUUID();
        compensating(booking, eventId);
        compensating(booking, eventId);
        assertThat(failedEvents(booking, "BOOKING_CLOSED")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM processed_event WHERE consumer = ? AND event_id = ?",
                Integer.class, BookingEventConsumer.GROUP, eventId)).isEqualTo(1);
    }

    @Test
    void oneHundredRacesOfCreateAgainstCompensating() throws Exception {
        var pool = Executors.newFixedThreadPool(2);
        try {
            int created = 0;
            int refused = 0;
            for (int i = 0; i < 100; i++) {
                UUID booking = UUID.randomUUID();
                var gate = new CyclicBarrier(2);
                Future<Boolean> create = pool.submit(() -> {
                    gate.await();
                    try {
                        creator.create(request(booking));
                        return true;
                    } catch (ApiException e) {
                        assertThat(e.code()).isEqualTo("BOOKING_CLOSED");
                        return false;
                    }
                });
                Future<?> close = pool.submit(() -> {
                    gate.await();
                    compensating(booking, UUID.randomUUID());
                    return null;
                });
                boolean row = create.get();
                close.get();
                if (row) {
                    created++;
                    assertThat(status(booking)).isEqualTo("FAILED");
                    assertThat(failedEvents(booking, "BOOKING_CLOSED")).isEqualTo(1);
                    assertThat(failedEvents(booking, "NO_PAYMENT")).isZero();
                } else {
                    refused++;
                    assertThat(jdbc.queryForObject("SELECT count(*) FROM payment WHERE booking_id = ?",
                            Integer.class, booking)).isZero();
                    assertThat(failedEvents(booking, "NO_PAYMENT")).isEqualTo(1);
                }
            }
            assertThat(created + refused).isEqualTo(100);
        } finally {
            pool.shutdownNow();
        }
    }
}
