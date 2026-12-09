package dev.seatflow.payment;

import static org.assertj.core.api.Assertions.assertThat;

import dev.seatflow.payment.app.BookingEventConsumer;
import dev.seatflow.payment.testsupport.PaymentStack;
import dev.seatflow.payment.testsupport.StubProvider;
import dev.seatflow.payment.testsupport.WebhookFixture;
import dev.seatflow.payment.testsupport.Webhooks;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Money-critical races on one payment (RFC 0002 5.2, lock order booking then row): the signed webhook, the worker's
 * status query and the booking's compensation (or the mismatch verifier) all start together behind a latch.
 * However they interleave: one settlement, one refund at most, and the refund cap holds.
 */
class WebhookRaceIT {

    private static final int ROUNDS = 15;
    private static WebhookFixture f;
    private static BookingEventConsumer consumer;

    @BeforeAll
    static void start() throws Exception {
        f = new WebhookFixture();
        consumer = f.w.app.getBean(BookingEventConsumer.class);
    }

    @AfterAll
    static void stop() {
        f.close();
    }

    @BeforeEach
    void clean() throws Exception {
        f.w.park();
        f.w.stub.up();
        f.w.stub.byReference("status-by-reference");
    }

    /** Runs the tasks on their own threads, released together; rethrows the first failure. */
    private static void together(List<Callable<Object>> tasks) throws Exception {
        CountDownLatch ready = new CountDownLatch(tasks.size());
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(tasks.size());
        try {
            List<Future<Object>> results = new ArrayList<>();
            for (Callable<Object> task : tasks) {
                results.add(pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    return task.call();
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            for (Future<Object> result : results) {
                result.get(60, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
    }

    /** CAPTURED and due for the worker's status query (the 5 s grace has passed). */
    private UUID capturedAndDue() {
        UUID payment = f.captured();
        f.w.jdbc.update("UPDATE payment SET captured_at = now() - interval '10 seconds', "
                + "next_retry_at = now() - interval '1 second' WHERE payment_id = ?", payment);
        return payment;
    }

    private void compensating(UUID booking) {
        consumer.on(PaymentStack.bookingEvent("BookingCompensating", UUID.randomUUID(), booking,
                "{\"bookingId\":\"" + booking + "\",\"showId\":\"s1\",\"reason\":\"SEAT_LOST\",\"amountPaise\":45000,"
                        + "\"currency\":\"INR\"}"));
    }

    @Test
    void webhookStatusQueryAndCompensationOnOnePayment() throws Exception {
        for (int round = 0; round < ROUNDS; round++) {
            UUID payment = capturedAndDue();
            UUID booking = f.w.bookingOf(payment);
            String webhook = Webhooks.succeeded(UUID.randomUUID(), booking, 45000);

            together(List.of(
                    () -> Webhooks.deliver(f.w.app, webhook).status(),
                    () -> f.w.worker.tick(),
                    () -> {
                        compensating(booking);
                        return null;
                    }));

            assertThat(f.w.status(payment)).as("round %d", round).isEqualTo("SETTLED");
            assertThat(f.w.events("PaymentSettled", payment)).as("round %d", round).isEqualTo(1);
            assertThat(f.w.events("LedgerTransactionPosted", payment)).as("round %d", round).isEqualTo(1);
            assertThat(f.refunds(payment)).as("round %d", round).isEqualTo(1);       // compensation always owes one
            assertThat(f.w.events("RefundCreated", payment)).as("round %d", round).isEqualTo(1);
            var row = f.row(payment);
            assertThat((Long) row.get("refunded_paise") + (Long) row.get("refund_reserved_paise"))
                    .as("round %d: cap", round).isLessThanOrEqualTo(45000L);
            assertThat(row.get("refund_reserved_paise")).as("round %d", round).isEqualTo(45000L);
        }
    }

    @Test
    void webhookAndStatusQueryAloneSettleOnce() throws Exception {
        for (int round = 0; round < ROUNDS; round++) {
            UUID payment = capturedAndDue();
            String webhook = Webhooks.succeeded(UUID.randomUUID(), f.w.bookingOf(payment), 45000);

            together(List.of(
                    () -> Webhooks.deliver(f.w.app, webhook).status(),
                    () -> Webhooks.deliver(f.w.app, webhook).status(),
                    () -> f.w.worker.tick()));

            assertThat(f.w.status(payment)).isEqualTo("SETTLED");
            assertThat(f.w.events("PaymentSettled", payment)).as("round %d", round).isEqualTo(1);
            assertThat(f.w.events("LedgerTransactionPosted", payment)).as("round %d", round).isEqualTo(1);
            assertThat(f.refunds(payment)).isZero();
        }
    }

    @Test
    void aMatchedWebhookRacingTheMismatchVerifierSettlesOnceAndNeverRefunds() throws Exception {
        for (int round = 0; round < ROUNDS; round++) {
            UUID payment = f.captured();
            UUID booking = f.w.bookingOf(payment);
            // a wrong-amount webhook scheduled the verification; the provider's record is the right one
            Webhooks.deliver(f.w.app, Webhooks.succeeded(UUID.randomUUID(), booking, 40000));
            assertThat(f.row(payment).get("verify_due_at")).isNotNull();
            f.w.stub.raw("by-reference", 200, "{\"paymentId\":\"" + Webhooks.PROVIDER_PAYMENT + "\",\"reference\":\""
                    + StubProvider.EXAMPLE_REFERENCE + "\",\"status\":\"succeeded\",\"amountMinor\":45000,"
                    + "\"currency\":\"INR\",\"ledgerTransactionId\":\"" + Webhooks.LEDGER_TXN + "\",\"attention\":false}");
            String right = Webhooks.succeeded(UUID.randomUUID(), booking, 45000);

            together(List.of(
                    () -> Webhooks.deliver(f.w.app, right).status(),
                    () -> f.verifier.sweep(10)));

            assertThat(f.w.status(payment)).as("round %d", round).isEqualTo("SETTLED");
            assertThat(f.w.events("PaymentSettled", payment)).as("round %d", round).isEqualTo(1);
            assertThat(f.w.events("PaymentMismatched", payment)).as("round %d", round).isZero();
            assertThat(f.refunds(payment)).as("round %d", round).isZero();
            assertThat(f.row(payment).get("escalation_reason")).as("round %d", round).isNull();
        }
    }
}
