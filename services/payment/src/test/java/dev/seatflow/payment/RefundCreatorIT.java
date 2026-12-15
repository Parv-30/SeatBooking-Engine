package dev.seatflow.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.seatflow.payment.app.BookingEventConsumer;
import dev.seatflow.payment.app.EventContext;
import dev.seatflow.payment.app.OwedRefunds;
import dev.seatflow.payment.app.RefundCommand;
import dev.seatflow.payment.app.RefundCommand.Basis;
import dev.seatflow.payment.app.RefundOutcome;
import dev.seatflow.payment.testsupport.PaymentStack;
import dev.seatflow.payment.testsupport.RefundFixture;
import dev.seatflow.platform.inbox.ImpossibleEventException;
import dev.seatflow.platform.inbox.InvalidMessageException;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;

class RefundCreatorIT {

    private static ConfigurableApplicationContext app;
    private static RefundFixture fx;
    private static BookingEventConsumer consumer;
    private static OwedRefunds owed;

    @BeforeAll
    static void start() {
        app = PaymentStack.start();
        fx = new RefundFixture(app);
        consumer = app.getBean(BookingEventConsumer.class);
        owed = app.getBean(OwedRefunds.class);
    }

    @AfterAll
    static void stop() {
        app.close();
    }

    private static RefundCommand policy(UUID b, long requested, int slab) {
        return new RefundCommand(b, Basis.POLICY, requested, slab, "CUSTOMER", new EventContext("evt-1"));
    }

    private static void compensating(UUID booking) {
        consumer.on(PaymentStack.bookingEvent("BookingCompensating", UUID.randomUUID(), booking,
                "{\"bookingId\":\"" + booking + "\",\"showId\":\"s1\",\"reason\":\"SEAT_LOST\",\"amountPaise\":45000,"
                        + "\"currency\":\"INR\"}"));
    }

    @Test
    void aPolicyRefundIsCreatedAndReserved() {
        UUID b = fx.settled(45000);
        assertThat(fx.create(b, policy(b, 33750, 75))).isEqualTo(RefundOutcome.CREATED);
        var r = fx.refund(b);
        assertThat(r.get("status")).isEqualTo("REQUESTED");
        assertThat(r.get("amount_paise")).isEqualTo(33750L);
        assertThat(r.get("requested_paise")).isEqualTo(33750L);
        assertThat(r.get("reserved_paise")).isEqualTo(33750L);
        assertThat(r.get("fee_paise")).isEqualTo(11250L);
        assertThat(r.get("reference")).isEqualTo("refund:" + b);
        assertThat(fx.reserved(b)).isEqualTo(33750L);
        assertThat(fx.events(b, "RefundCreated")).isEqualTo(1);
        assertThat(fx.events(b, "RefundRejected")).isZero();
    }

    @Test
    void theAmountIsFlooredAndTheRemainderIsTheFee() {
        UUID b = fx.settled(10001);
        assertThat(fx.create(b, policy(b, 5000, 50))).isEqualTo(RefundOutcome.CREATED);
        assertThat(fx.refund(b).get("amount_paise")).isEqualTo(5000L);
        assertThat(fx.refund(b).get("fee_paise")).isEqualTo(5001L);
    }

    @Test
    void aSecondRequestForTheBookingIsExistsWithNoSecondEvent() {
        UUID b = fx.settled(45000);
        assertThat(fx.create(b, RefundCommand.full(b, "COMPENSATION", EventContext.NONE)))
                .isEqualTo(RefundOutcome.CREATED);
        assertThat(fx.refund(b).get("amount_paise")).isEqualTo(45000L);
        assertThat(fx.create(b, RefundCommand.full(b, "COMPENSATION", EventContext.NONE)))
                .isEqualTo(RefundOutcome.EXISTS);
        assertThat(fx.create(b, policy(b, 40500, 90))).isEqualTo(RefundOutcome.EXISTS);
        assertThat(fx.events(b, "RefundCreated")).isEqualTo(1);
        assertThat(fx.reserved(b)).isEqualTo(45000L);
    }

    @Test
    void aMismatchedPostingRefundsExactlyWhatWasPosted() {
        UUID b = fx.payment(45000, "CAPTURED");
        fx.jdbc.update("UPDATE payment SET posted_paise = 50000, posted_currency = 'INR', "
                + "escalation_reason = 'MISMATCH' WHERE booking_id = ?", b);
        assertThat(fx.create(b, new RefundCommand(b, Basis.MISMATCH, null, null, "MISMATCH", EventContext.NONE)))
                .isEqualTo(RefundOutcome.CREATED);
        assertThat(fx.refund(b).get("amount_paise")).isEqualTo(50000L);
        assertThat(fx.refund(b).get("fee_paise")).isEqualTo(0L);
        assertThat(fx.reserved(b)).isEqualTo(50000L);
    }

    @Test
    void aRefundForAPaymentThatIsNotSettledIsImpossible() {
        for (String state : new String[] {"INITIATED", "CAPTURE_PENDING", "UNKNOWN", "CAPTURED", "FAILED"}) {
            UUID b = fx.payment(1000, state);
            assertThatThrownBy(() -> fx.create(b, policy(b, 900, 90))).as(state)
                    .isInstanceOf(ImpossibleEventException.class);
            assertThat(fx.jdbc.queryForObject("SELECT count(*) FROM refund WHERE booking_id = ?", Integer.class, b))
                    .isZero();
        }
    }

    @Test
    void nothingToRefundCreatesNothing() {
        UUID b = fx.settled(1000);
        assertThat(fx.create(b, policy(b, 0, 0))).isEqualTo(RefundOutcome.NOTHING);
        assertThat(fx.jdbc.queryForObject("SELECT count(*) FROM refund WHERE booking_id = ?", Integer.class, b)).isZero();
        assertThat(fx.events(b, "RefundCreated")).isZero();
    }

    @Test
    void refundRequestedEventCreatesThePolicyRefundOnceEvenWhenRedelivered() {
        UUID b = fx.settled(45000);
        UUID eventId = UUID.randomUUID();
        String body = "{\"bookingId\":\"" + b + "\",\"amountPaise\":33750,\"slabPercent\":75,\"feePaise\":11250,"
                + "\"policyId\":\"p1\",\"trigger\":\"CUSTOMER\"}";
        consumer.on(PaymentStack.bookingEvent("RefundRequested", eventId, b, body));
        consumer.on(PaymentStack.bookingEvent("RefundRequested", eventId, b, body));
        consumer.on(PaymentStack.bookingEvent("RefundRequested", UUID.randomUUID(), b, body));   // re-issued
        assertThat(fx.refund(b).get("trigger")).isEqualTo("CUSTOMER");
        assertThat(fx.refund(b).get("amount_paise")).isEqualTo(33750L);
        assertThat(fx.events(b, "RefundCreated")).isEqualTo(1);
        assertThat(fx.reserved(b)).isEqualTo(33750L);
    }

    /** A cancelled show: Booking asks for 100% outside any slab, and Payment's own arithmetic agrees. */
    @Test
    void aCancelledShowRefundsTheWholePaymentWithNoFee() {
        UUID b = fx.settled(45001);
        consumer.on(PaymentStack.bookingEvent("RefundRequested", UUID.randomUUID(), b, "{\"bookingId\":\"" + b
                + "\",\"amountPaise\":45001,\"slabPercent\":100,\"feePaise\":0,\"policyId\":\"p1\","
                + "\"trigger\":\"SHOW_CANCELLED\"}"));
        assertThat(fx.refund(b).get("trigger")).isEqualTo("SHOW_CANCELLED");
        assertThat(fx.refund(b).get("amount_paise")).isEqualTo(45001L);
        assertThat(fx.refund(b).get("fee_paise")).isEqualTo(0L);
        assertThat(fx.events(b, "RefundCreated")).isEqualTo(1);
        assertThat(fx.reserved(b)).isEqualTo(45001L);
    }

    @Test
    void refundRequestedForAnUnsettledOrMissingPaymentIsImpossibleAndInvalidInputIsRejected() {
        UUID unsettled = fx.payment(1000, "CAPTURED");
        String body = "{\"bookingId\":\"%s\",\"amountPaise\":900,\"slabPercent\":90,\"feePaise\":100,"
                + "\"policyId\":\"p1\",\"trigger\":\"CUSTOMER\"}";
        assertThatThrownBy(() -> consumer.on(PaymentStack.bookingEvent("RefundRequested", UUID.randomUUID(),
                unsettled, body.formatted(unsettled)))).isInstanceOf(ImpossibleEventException.class);
        UUID none = UUID.randomUUID();
        assertThatThrownBy(() -> consumer.on(PaymentStack.bookingEvent("RefundRequested", UUID.randomUUID(), none,
                body.formatted(none)))).isInstanceOf(ImpossibleEventException.class);
        UUID b = fx.settled(1000);
        assertThatThrownBy(() -> consumer.on(PaymentStack.bookingEvent("RefundRequested", UUID.randomUUID(), b,
                "{\"bookingId\":\"" + b + "\",\"amountPaise\":900,\"slabPercent\":190,\"trigger\":\"CUSTOMER\"}")))
                .isInstanceOf(InvalidMessageException.class);
        assertThat(fx.jdbc.queryForObject("SELECT count(*) FROM refund WHERE booking_id IN (?, ?, ?)", Integer.class,
                unsettled, none, b)).isZero();
    }

    @Test
    void compensatingASettledPaymentRefundsItInFullInTheSameTransaction() {
        UUID b = fx.settled(45000);
        compensating(b);
        assertThat(fx.refund(b).get("status")).isEqualTo("REQUESTED");
        assertThat(fx.refund(b).get("amount_paise")).isEqualTo(45000L);
        assertThat(fx.refund(b).get("trigger")).isEqualTo("COMPENSATION");
        assertThat(fx.reserved(b)).isEqualTo(45000L);
        compensating(b);                                           // re-issued: nothing more
        assertThat(fx.events(b, "RefundCreated")).isEqualTo(1);
        assertThat(owed.sweep(100)).isZero();
    }

    @Test
    void aPaymentThatSettledAfterCompensationIsRefundedBySweepExactlyOnce() throws Exception {
        // Task 23 left refund_on_settle = true on a SETTLED payment with no refund row.
        UUID lost = fx.settled(45000);
        fx.jdbc.update("UPDATE payment SET refund_on_settle = true WHERE booking_id = ?", lost);
        UUID done = fx.settled(2000);                              // already refunded: must not be doubled
        fx.jdbc.update("UPDATE payment SET refund_on_settle = true WHERE booking_id = ?", done);
        fx.create(done, RefundCommand.full(done, "COMPENSATION", EventContext.NONE));
        UUID notOwed = fx.settled(3000);                           // no flag: a plain settled payment
        UUID inFlight = fx.payment(4000, "CAPTURED");              // flagged but not settled yet
        fx.jdbc.update("UPDATE payment SET refund_on_settle = true WHERE booking_id = ?", inFlight);

        var pool = java.util.concurrent.Executors.newFixedThreadPool(4);
        try {
            var runs = new java.util.ArrayList<java.util.concurrent.Future<Integer>>();
            var gate = new java.util.concurrent.CyclicBarrier(4);
            for (int i = 0; i < 4; i++) {
                runs.add(pool.submit(() -> {
                    gate.await();
                    return owed.sweep(1000);
                }));
            }
            for (var run : runs) {
                run.get();
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(fx.jdbc.queryForObject("SELECT count(*) FROM refund WHERE booking_id = ?", Integer.class, lost))
                .isEqualTo(1);
        assertThat(fx.refund(lost).get("amount_paise")).isEqualTo(45000L);
        assertThat(fx.reserved(lost)).isEqualTo(45000L);
        assertThat(fx.events(lost, "RefundCreated")).isEqualTo(1);
        assertThat(fx.events(done, "RefundCreated")).isEqualTo(1);
        assertThat(fx.reserved(done)).isEqualTo(2000L);
        assertThat(fx.jdbc.queryForObject("SELECT count(*) FROM refund WHERE booking_id IN (?, ?)", Integer.class,
                notOwed, inFlight)).isZero();
        assertThat(owed.sweep(1000)).isZero();                     // idempotent
    }
}
