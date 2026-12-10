package dev.seatflow.payment;

import static org.assertj.core.api.Assertions.assertThat;

import dev.seatflow.payment.app.BookingEventConsumer;
import dev.seatflow.payment.testsupport.PaymentStack;
import dev.seatflow.payment.testsupport.RefundFixture;
import dev.seatflow.payment.testsupport.WebhookFixture;
import dev.seatflow.payment.testsupport.Webhooks;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * RFC 0002 M1 for Payment: both of its consumers (the booking events and the provider webhook) get one event several
 * times, at once and after, and change the business once.
 */
class InboxIT {

    private static WebhookFixture f;
    private static RefundFixture refunds;
    private static BookingEventConsumer consumer;

    @BeforeAll
    static void start() throws Exception {
        f = new WebhookFixture();
        refunds = new RefundFixture(f.w.app);
        consumer = f.w.app.getBean(BookingEventConsumer.class);
        f.w.park();
    }

    @AfterAll
    static void stop() {
        f.close();
    }

    /** Two deliveries at the same moment, then one more. */
    private static void thrice(Callable<Object> delivery) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CyclicBarrier start = new CyclicBarrier(2);
            List<Future<Object>> running = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                running.add(pool.submit(() -> {
                    start.await();
                    return delivery.call();
                }));
            }
            for (Future<Object> one : running) {
                one.get(30, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
        delivery.call();
    }

    private static void bookingEvent(String type, UUID booking, String payload) throws Exception {
        UUID eventId = UUID.randomUUID();
        var record = PaymentStack.bookingEvent(type, eventId, booking, payload);
        thrice(() -> {
            consumer.on(record);
            return null;
        });
        assertThat(f.w.jdbc.queryForList("SELECT consumer FROM processed_event WHERE event_id = ?", String.class,
                eventId)).containsExactly(BookingEventConsumer.GROUP);
    }

    /** Carries every field the three booking-closing schemas require. */
    private static String body(UUID booking) {
        return "{\"bookingId\":\"" + booking + "\",\"showId\":\"show-1\",\"reason\":\"TEST\","
                + "\"amountPaise\":45000,\"currency\":\"INR\"}";
    }

    private static int flags(UUID booking) {
        return f.w.jdbc.queryForObject("SELECT count(*) FROM booking_flag WHERE booking_id = ?", Integer.class, booking);
    }

    private static int refundRows(UUID booking) {
        return f.w.jdbc.queryForObject("SELECT count(*) FROM refund WHERE booking_id = ?", Integer.class, booking);
    }

    @Test
    void bookingCompensating() throws Exception {
        UUID settled = refunds.settled(45000);
        bookingEvent("BookingCompensating", settled, body(settled));
        assertThat(refundRows(settled)).isEqualTo(1);
        assertThat(refunds.events(settled, "RefundCreated")).isEqualTo(1);
        assertThat(refunds.reserved(settled)).isEqualTo(45000);
        assertThat(flags(settled)).isEqualTo(1);

        // without a payment it answers once per eventId, so a second answer would show a second execution
        UUID none = UUID.randomUUID();
        bookingEvent("BookingCompensating", none, body(none));
        assertThat(refunds.events(none, "PaymentFailed")).isEqualTo(1);
    }

    @Test
    void bookingExpiredAndBookingFailed() throws Exception {
        for (String type : List.of("BookingExpired", "BookingFailed")) {
            UUID booking = refunds.payment(45000, "INITIATED");
            bookingEvent(type, booking, body(booking));
            assertThat(refunds.events(booking, "PaymentFailed")).as(type).isEqualTo(1);
            assertThat(flags(booking)).as(type).isEqualTo(1);
        }
    }

    @Test
    void refundRequested() throws Exception {
        UUID booking = refunds.settled(45000);
        bookingEvent("RefundRequested", booking, "{\"bookingId\":\"" + booking + "\",\"amountPaise\":33750,"
                + "\"slabPercent\":75,\"feePaise\":11250,\"policyId\":\"p1\",\"trigger\":\"CUSTOMER\"}");
        assertThat(refundRows(booking)).isEqualTo(1);
        assertThat(refunds.events(booking, "RefundCreated")).isEqualTo(1);
        assertThat(refunds.reserved(booking)).isEqualTo(33750);
    }

    @Test
    void theProviderWebhook() throws Exception {
        UUID payment = f.pending();
        UUID eventId = UUID.randomUUID();
        String body = Webhooks.succeeded(eventId, f.w.bookingOf(payment), 45000);

        thrice(() -> {
            assertThat(Webhooks.deliver(f.w.app, body).status()).isEqualTo(200);
            return null;
        });

        assertThat(f.inbox(eventId)).isEqualTo(1);
        assertThat(f.w.status(payment)).isEqualTo("SETTLED");
        assertThat(f.w.events("PaymentSettled", payment)).isEqualTo(1);
        assertThat(f.w.events("LedgerTransactionPosted", payment)).isEqualTo(1);
    }
}
